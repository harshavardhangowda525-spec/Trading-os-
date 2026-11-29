package com.tradeos.ai.domain.lifecycle

import com.google.gson.Gson
import com.tradeos.ai.core.model.AiMarketInterpretation
import com.tradeos.ai.core.model.AiTriggerReason
import com.tradeos.ai.core.model.Candle
import com.tradeos.ai.core.model.DataFeedMode
import com.tradeos.ai.core.model.HypotheticalAction
import com.tradeos.ai.core.model.IndicatorSnapshot
import com.tradeos.ai.core.model.JournalEntry
import com.tradeos.ai.core.model.OrderApprovalStatus
import com.tradeos.ai.core.model.SimulatedOrderStatus
import com.tradeos.ai.core.model.StrategySignal
import com.tradeos.ai.core.model.Timeframe
import com.tradeos.ai.core.model.TradeLifecycleState
import com.tradeos.ai.core.time.NseSessionCalendar
import com.tradeos.ai.data.db.TradeOsRepository
import com.tradeos.ai.data.zerodha.ZerodhaKiteAdapter
import com.tradeos.ai.domain.ai.AnthropicIntelligenceEngine
import com.tradeos.ai.domain.analytics.PerformanceAnalyticsEngine
import com.tradeos.ai.domain.broker.SimulatedBrokerEngine
import com.tradeos.ai.domain.eod.EndOfDayReportGenerator
import com.tradeos.ai.domain.quant.CandleAggregator
import com.tradeos.ai.domain.quant.QuantIndicatorEngine
import com.tradeos.ai.domain.risk.DeterministicRiskEngine
import com.tradeos.ai.domain.strategy.StrategyEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Autonomous 15-Step Operating Engine & 9-Stage Deterministic Trade Lifecycle State Machine (Sections 4 & 12).
 *
 * State Machine Path:
 * MARKET_MONITORING -> SIGNAL_DETECTED -> AI_REVIEW -> RISK_VALIDATION
 * -> SIMULATED_ORDER -> SIMULATED_POSITION -> EXIT -> JOURNAL -> PERFORMANCE_REVIEW -> MARKET_MONITORING.
 *
 * - Persists every state transition with timestamps and JSON evidence.
 * - Restores state cleanly after process death / restart without duplicating simulated orders.
 * - Immediately obeys Emergency Stop.
 * - Continues full local quantitative + risk + paper simulation even if Anthropic AI budget is exhausted.
 */
class AutonomousEngineCoordinator(
    val repository: TradeOsRepository,
    val zerodhaAdapter: ZerodhaKiteAdapter,
    val aiEngine: AnthropicIntelligenceEngine,
    val strategyEngine: StrategyEngine,
    val riskEngine: DeterministicRiskEngine,
    val eodGenerator: EndOfDayReportGenerator = EndOfDayReportGenerator(repository),
    private val gson: Gson = Gson()
) {
    private val cycleMutex = Mutex()

    private val _latestSnapshot = MutableStateFlow<IndicatorSnapshot?>(null)
    val latestSnapshot: StateFlow<IndicatorSnapshot?> = _latestSnapshot.asStateFlow()

    private val _latestAiInterpretation = MutableStateFlow<AiMarketInterpretation?>(null)
    val latestAiInterpretation: StateFlow<AiMarketInterpretation?> = _latestAiInterpretation.asStateFlow()

    private val _latestCandidateSignal = MutableStateFlow<StrategySignal?>(null)
    val latestCandidateSignal: StateFlow<StrategySignal?> = _latestCandidateSignal.asStateFlow()

    /**
     * Crash-safe state restoration on startup (Section 12).
     * Reconciles persisted singleton state with open positions/orders so zero duplicate trades occur.
     */
    suspend fun restoreAfterRestart(nowMs: Long = System.currentTimeMillis()) = cycleMutex.withLock {
        val state = repository.getRuntimeState()
        val openPositions = repository.getOpenPositions()
        val pendingOrders = repository.getPendingApprovalOrders()

        when {
            openPositions.isNotEmpty() -> {
                val primary = openPositions.first()
                if (state.lifecycleState != TradeLifecycleState.SIMULATED_POSITION || state.activePositionId != primary.positionId) {
                    repository.transitionState(
                        toState = TradeLifecycleState.SIMULATED_POSITION,
                        correlationId = primary.correlationId,
                        reason = "Restored open simulated position ${primary.positionId} after application restart without duplication.",
                        evidenceJson = gson.toJson(mapOf("positionId" to primary.positionId, "qty" to primary.quantity)),
                        activePositionId = primary.positionId,
                        activeOrderId = primary.entryOrderId,
                        nowMs = nowMs
                    )
                }
                repository.logActivity(
                    category = "LIFECYCLE",
                    headline = "State restored: monitoring open simulated position (${primary.quantity} ${primary.symbol} @ ₹${f2(primary.entryPrice)})",
                    evidenceJson = gson.toJson(primary),
                    severity = "INFO",
                    correlationId = primary.correlationId,
                    nowMs = nowMs
                )
            }
            pendingOrders.isNotEmpty() -> {
                val staged = pendingOrders.first()
                repository.transitionState(
                    toState = TradeLifecycleState.SIMULATED_ORDER,
                    correlationId = staged.correlationId,
                    reason = "Restored pending human-review simulated order ${staged.orderId}.",
                    activePositionId = null,
                    activeOrderId = staged.orderId,
                    nowMs = nowMs
                )
            }
            state.lifecycleState != TradeLifecycleState.MARKET_MONITORING -> {
                repository.transitionState(
                    toState = TradeLifecycleState.MARKET_MONITORING,
                    correlationId = state.activeCorrelationId ?: "recovery_$nowMs",
                    reason = "Recovered interrupted intermediate state (${state.lifecycleState}) safely back to MARKET_MONITORING.",
                    activePositionId = null,
                    activeOrderId = null,
                    nowMs = nowMs
                )
                repository.logActivity(
                    category = "LIFECYCLE",
                    headline = "Recovered cleanly to MARKET_MONITORING after restart",
                    severity = "INFO",
                    nowMs = nowMs
                )
            }
        }

        // Hydrate latest indicator snapshot from stored candles immediately
        val stored = repository.loadCompletedCandles("NIFTYBEES", "NSE", Timeframe.M15, 250)
        if (stored.isNotEmpty()) {
            _latestSnapshot.value = QuantIndicatorEngine.analyze(stored)
        }
    }

    /**
     * Prominent Emergency Stop (Section 10): immediately suspends all new simulation activity
     * and cancels any pending unexecuted simulated orders.
     */
    suspend fun triggerEmergencyStop(engage: Boolean, nowMs: Long = System.currentTimeMillis()) = cycleMutex.withLock {
        repository.updateEngineFlags(emergencyStopActive = engage, nowMs = nowMs)
        if (engage) {
            for (pending in repository.getPendingApprovalOrders()) {
                repository.saveSimulatedOrder(
                    pending.copy(
                        approvalStatus = OrderApprovalStatus.RISK_REJECTED,
                        orderStatus = SimulatedOrderStatus.CANCELLED,
                        rejectionReason = "Cancelled by Emergency Stop",
                        updatedAtMs = nowMs
                    )
                )
            }
            repository.logActivity(
                category = "SECURITY",
                headline = "EMERGENCY STOP ENGAGED — All new simulated entries immediately suspended",
                severity = "CRITICAL",
                nowMs = nowMs
            )
            repository.logSecurityAudit("USER", "EMERGENCY_STOP", "ENGAGED", "Suspended all new simulation activity", nowMs)
        } else {
            repository.logActivity(
                category = "SECURITY",
                headline = "Emergency Stop released — Autonomous monitoring resumed",
                severity = "INFO",
                nowMs = nowMs
            )
            repository.logSecurityAudit("USER", "EMERGENCY_STOP", "RELEASED", "Resumed autonomous paper monitoring", nowMs)
        }
    }

    /**
     * Human Order-Review Practice Workflow (Section 11): approves or rejects a staged simulated order.
     */
    suspend fun reviewStagedOrder(orderId: String, approve: Boolean, nowMs: Long = System.currentTimeMillis()): Boolean = cycleMutex.withLock {
        val staged = repository.getPendingApprovalOrders().firstOrNull { it.orderId == orderId } ?: return@withLock false
        val candles = repository.loadCompletedCandles(staged.symbol, staged.exchange, Timeframe.M15, 250)
        val latestCandle = candles.lastOrNull() ?: return@withLock false
        val snap = QuantIndicatorEngine.analyze(candles) ?: return@withLock false

        if (!approve) {
            val rejected = staged.copy(
                approvalStatus = OrderApprovalStatus.HUMAN_REJECTED,
                orderStatus = SimulatedOrderStatus.REJECTED,
                rejectionReason = "Manually rejected in Simulated Order-Review Queue",
                updatedAtMs = nowMs
            )
            repository.saveSimulatedOrder(rejected)
            repository.insertJournalEntry(
                JournalEntry(
                    journalId = "JRN-HREJ-${staged.orderId}",
                    correlationId = staged.correlationId,
                    positionId = null,
                    isSimulated = true,
                    eventOutcome = "HUMAN_REJECTED",
                    symbol = staged.symbol,
                    exchange = staged.exchange,
                    strategyId = staged.strategyId.id,
                    aiAssisted = _latestAiInterpretation.value != null,
                    tradingDateIst = NseSessionCalendar.tradingDateIst(nowMs),
                    hourIst = NseSessionCalendar.hourIst(nowMs),
                    entryTimeMs = nowMs,
                    exitTimeMs = null,
                    entryPrice = staged.requestedPrice,
                    exitPrice = null,
                    quantity = staged.requestedQty,
                    stopLossPrice = staged.stopLossPrice,
                    targetPrice = staged.targetPrice,
                    marketRegime = snap.regime,
                    indicatorSnapshotJson = gson.toJson(mapOf("close" to snap.closePrice, "rsi14" to snap.rsi14)),
                    aiInterpretationJson = _latestAiInterpretation.value?.let { gson.toJson(it) },
                    riskResultJson = """{"approved":true,"humanReview":"REJECTED"}""",
                    estimatedFeesInr = 0.0,
                    grossPnlInr = 0.0,
                    netPnlInr = 0.0,
                    chartSnapshotPath = null,
                    errorsText = null,
                    lessonsNotes = "Simulated order manually rejected during human approval review.",
                    createdAtMs = nowMs
                )
            )
            repository.transitionState(
                toState = TradeLifecycleState.MARKET_MONITORING,
                correlationId = staged.correlationId,
                reason = "Human rejected staged simulated order ${staged.orderId}",
                activePositionId = null,
                activeOrderId = null,
                nowMs = nowMs
            )
            repository.logActivity("EXECUTION", "Simulated order ${staged.orderId} rejected by user", gson.toJson(rejected), "WARNING", staged.correlationId, nowMs)
            return@withLock true
        }

        val approvedBase = staged.copy(approvalStatus = OrderApprovalStatus.HUMAN_APPROVED_SIM, updatedAtMs = nowMs)
        val fillOutcome = SimulatedBrokerEngine.fillOrderAgainstCandle(
            baseOrder = approvedBase,
            candle = latestCandle,
            invalidationPrice = staged.stopLossPrice,
            aiAssisted = _latestAiInterpretation.value != null,
            atrPct = snap.atrPercent ?: 0.35,
            nowMs = nowMs
        )
        repository.saveSimulatedOrder(fillOutcome.order)
        val opened = fillOutcome.openedPosition
        if (opened != null) {
            val curState = repository.getRuntimeState()
            repository.saveSimulatedPosition(opened)
            repository.updateEngineFlags(virtualCashInr = curState.virtualCashInr + fillOutcome.cashDeltaInr, nowMs = nowMs)
            repository.transitionState(
                toState = TradeLifecycleState.SIMULATED_POSITION,
                correlationId = opened.correlationId,
                reason = "Human-approved simulated order filled at ₹${f2(opened.entryPrice)}",
                evidenceJson = gson.toJson(opened),
                activePositionId = opened.positionId,
                activeOrderId = fillOutcome.order.orderId,
                nowMs = nowMs
            )
            repository.logActivity(
                category = "EXECUTION",
                headline = "Simulated position opened (${opened.quantity} ${opened.symbol} @ ₹${f2(opened.entryPrice)})",
                evidenceJson = gson.toJson(opened),
                severity = "SUCCESS",
                correlationId = opened.correlationId,
                nowMs = nowMs
            )
        }
        return@withLock true
    }

    /**
     * Executes one complete 15-step Autonomous Operating Cycle on validated market candles (Section 4).
     */
    suspend fun runAutonomousCycle(
        candlesInput: List<Candle>,
        evaluationTimeMs: Long = System.currentTimeMillis(),
        manualAiRequest: Boolean = false
    ) = cycleMutex.withLock {
        // Steps 1-4: Confirm market status & validate completed OHLCV integrity
        val cleanCandles = CandleAggregator.sanitizeCausalCompletedSeries(candlesInput, evaluationTimeMs)
        if (cleanCandles.isEmpty()) {
            repository.logActivity("MARKET_DATA", "No valid completed candles available; cycle skipped", "{}", "WARNING", nowMs = evaluationTimeMs)
            return@withLock
        }
        repository.upsertCandles(cleanCandles.takeLast(50))

        val latestBar = cleanCandles.last()
        val runtime = repository.getRuntimeState()
        val isNewCandle = latestBar.closeTimeMs > runtime.lastProcessedCandleMs

        if (isNewCandle) {
            repository.logActivity(
                category = "CANDLE",
                headline = "Verifying latest completed candle (${latestBar.symbol} ${latestBar.timeframe.code} Close ₹${f2(latestBar.close)})",
                evidenceJson = gson.toJson(latestBar),
                severity = "INFO",
                nowMs = evaluationTimeMs
            )
        }

        // Steps 6-7: Calculate technical indicators & detect market structure locally
        val snapshot = QuantIndicatorEngine.analyze(cleanCandles, asOfCloseTimeMs = evaluationTimeMs) ?: return@withLock
        _latestSnapshot.value = snapshot

        if (isNewCandle) {
            repository.logActivity(
                category = "QUANT",
                headline = "Calculating technical indicators (Regime=${snapshot.regime}, RSI=${f1n(snapshot.rsi14)}, VWAP=₹${f2n(snapshot.vwap)})",
                evidenceJson = gson.toJson(
                    mapOf(
                        "regime" to snapshot.regime.name,
                        "direction" to snapshot.direction.name,
                        "ema9" to snapshot.ema9,
                        "ema20" to snapshot.ema20,
                        "ema50" to snapshot.ema50,
                        "rsi14" to snapshot.rsi14,
                        "vwap" to snapshot.vwap,
                        "atr14" to snapshot.atr14,
                        "structure" to snapshot.structure.summary
                    )
                ),
                severity = "INFO",
                nowMs = evaluationTimeMs
            )
            repository.logActivity(
                category = "STRUCTURE",
                headline = "Evaluating market structure: ${snapshot.structure.summary}",
                evidenceJson = gson.toJson(snapshot.structure),
                severity = "INFO",
                nowMs = evaluationTimeMs
            )
        }

        // Steps 13-14: Monitor open simulated positions & apply OCO Stop-Loss / Target / EOD exits
        val sessionState = NseSessionCalendar.getSessionState(latestBar.closeTimeMs, riskEngine.constraints.sessionClosingCutoffMinutesBeforeClose)
        val forceEodExit = sessionState == NseSessionCalendar.MarketSessionState.POST_MARKET_CLOSED
        val openPositions = repository.getOpenPositions()

        if (openPositions.isNotEmpty()) {
            for (pos in openPositions) {
                val exitEval = SimulatedBrokerEngine.evaluateOpenPositionOnCandle(
                    position = pos,
                    candle = latestBar,
                    forceSessionSquareOff = forceEodExit,
                    atrPct = snapshot.atrPercent ?: 0.35
                )
                repository.saveSimulatedPosition(exitEval.updatedPosition)

                if (exitEval.closed) {
                    val closed = exitEval.updatedPosition
                    // Transition: SIMULATED_POSITION -> EXIT -> JOURNAL -> PERFORMANCE_REVIEW -> MARKET_MONITORING
                    repository.transitionState(
                        toState = TradeLifecycleState.EXIT,
                        correlationId = closed.correlationId,
                        reason = "Simulated position exited via ${closed.exitReason} @ ₹${f2(closed.exitPrice ?: latestBar.close)}",
                        evidenceJson = gson.toJson(closed),
                        activePositionId = closed.positionId,
                        nowMs = evaluationTimeMs
                    )

                    val freshState = repository.getRuntimeState()
                    val newConsecLosses = if (closed.realisedNetPnlInr <= 0.0) freshState.consecutiveLosses + 1 else 0
                    val newCooldown = if (newConsecLosses >= riskEngine.constraints.cooldownLossesThreshold) {
                        evaluationTimeMs + riskEngine.constraints.cooldownDurationMinutes * 60_000L
                    } else {
                        freshState.cooldownUntilMs
                    }
                    repository.updateEngineFlags(
                        virtualCashInr = freshState.virtualCashInr + exitEval.cashReturnedInr,
                        consecutiveLosses = newConsecLosses,
                        cooldownUntilMs = newCooldown,
                        lastProcessedCandleMs = latestBar.closeTimeMs,
                        nowMs = evaluationTimeMs
                    )

                    repository.transitionState(
                        toState = TradeLifecycleState.JOURNAL,
                        correlationId = closed.correlationId,
                        reason = "Recording closed simulated trade in Trading Journal",
                        activePositionId = null,
                        activeOrderId = null,
                        nowMs = evaluationTimeMs
                    )

                    val journalEntry = JournalEntry(
                        journalId = "JRN-${closed.positionId}",
                        correlationId = closed.correlationId,
                        positionId = closed.positionId,
                        isSimulated = true,
                        eventOutcome = "SIMULATED_TRADE_CLOSED",
                        symbol = closed.symbol,
                        exchange = closed.exchange,
                        strategyId = closed.strategyId.id,
                        aiAssisted = closed.aiAssisted,
                        tradingDateIst = NseSessionCalendar.tradingDateIst(closed.openedAtMs),
                        hourIst = NseSessionCalendar.hourIst(closed.openedAtMs),
                        entryTimeMs = closed.openedAtMs,
                        exitTimeMs = closed.closedAtMs,
                        entryPrice = closed.entryPrice,
                        exitPrice = closed.exitPrice,
                        quantity = closed.quantity,
                        stopLossPrice = closed.stopLossPrice,
                        targetPrice = closed.targetPrice,
                        marketRegime = snapshot.regime,
                        indicatorSnapshotJson = gson.toJson(mapOf("close" to snapshot.closePrice, "rsi14" to snapshot.rsi14, "vwap" to snapshot.vwap)),
                        aiInterpretationJson = _latestAiInterpretation.value?.let { gson.toJson(it) },
                        riskResultJson = """{"approved":true,"exit":"${closed.exitReason}"}""",
                        estimatedFeesInr = closed.estimatedTotalFeesInr,
                        grossPnlInr = closed.realisedGrossPnlInr,
                        netPnlInr = closed.realisedNetPnlInr,
                        chartSnapshotPath = null,
                        errorsText = null,
                        lessonsNotes = if (closed.realisedNetPnlInr > 0.0) {
                            "Target captured (+₹${f2(closed.realisedNetPnlInr)} net after ₹${f2(closed.estimatedTotalFeesInr)} fees) in ${snapshot.regime} regime."
                        } else {
                            "Risk contained via ${closed.exitReason} (₹${f2(closed.realisedNetPnlInr)} net); verify structure alignment before re-entry."
                        },
                        createdAtMs = evaluationTimeMs
                    )
                    repository.insertJournalEntry(journalEntry)

                    repository.transitionState(
                        toState = TradeLifecycleState.PERFORMANCE_REVIEW,
                        correlationId = closed.correlationId,
                        reason = "Recomputing cumulative expectancy, drawdown, and strategy metrics",
                        activePositionId = null,
                        activeOrderId = null,
                        nowMs = evaluationTimeMs
                    )
                    val perf = PerformanceAnalyticsEngine.compute(
                        repository.getAllJournalEntries(),
                        freshState.initialCapitalInr,
                        repository.getBudgetStatus(evaluationTimeMs).totalSpentUsd
                    )
                    repository.logActivity(
                        category = "EXECUTION",
                        headline = "Simulated position closed (${closed.exitReason}): Net ₹${f2(closed.realisedNetPnlInr)} | Total WinRate ${f1n(perf.winRatePct)}%",
                        evidenceJson = gson.toJson(closed),
                        severity = if (closed.realisedNetPnlInr > 0.0) "SUCCESS" else "WARNING",
                        correlationId = closed.correlationId,
                        nowMs = evaluationTimeMs
                    )

                    repository.transitionState(
                        toState = TradeLifecycleState.MARKET_MONITORING,
                        correlationId = closed.correlationId,
                        reason = "Completed performance review; returning to MARKET_MONITORING",
                        activePositionId = null,
                        activeOrderId = null,
                        nowMs = evaluationTimeMs
                    )
                } else if (isNewCandle) {
                    repository.logActivity(
                        category = "EXECUTION",
                        headline = "Monitoring simulated exit (${pos.symbol} LTP ₹${f2(latestBar.close)}, Unrealised ₹${f2(exitEval.updatedPosition.unrealisedPnlInr)})",
                        evidenceJson = gson.toJson(exitEval.updatedPosition),
                        severity = "INFO",
                        correlationId = pos.correlationId,
                        nowMs = evaluationTimeMs
                    )
                }
            }
        }

        // End-of-session automatic intelligence report generation
        if (forceEodExit && isNewCandle) {
            val todayIst = NseSessionCalendar.tradingDateIst(latestBar.closeTimeMs)
            eodGenerator.generateForSession(todayIst, latestBar.symbol, cleanCandles, evaluationTimeMs)
        }

        // Skip new entry evaluation if candle already processed (unless manual AI request)
        if (!isNewCandle && !manualAiRequest) return@withLock
        repository.updateEngineFlags(lastProcessedCandleMs = latestBar.closeTimeMs, nowMs = evaluationTimeMs)

        // Step 8: Identify potential simulated opportunities via local Strategy Engine
        val candidates = strategyEngine.evaluateAll(cleanCandles, snapshot)
        val topSignal = candidates.firstOrNull()
        _latestCandidateSignal.value = topSignal

        // Step 9-10: Event-driven Claude AI interpretation & strict validation
        val aiTrigger: AiTriggerReason? = aiEngine.determineTriggerIfWarranted(
            isNew15mCandleClosed = isNewCandle && latestBar.timeframe == Timeframe.M15,
            snapshot = snapshot,
            hasCandidateStrategySetup = topSignal != null,
            openPositions = repository.getOpenPositions(),
            isEndOfSession = false,
            manualUserRequest = manualAiRequest
        )

        var validatedAi: AiMarketInterpretation? = null
        if (topSignal != null) {
            repository.transitionState(
                toState = TradeLifecycleState.SIGNAL_DETECTED,
                correlationId = topSignal.correlationId,
                reason = "Candidate ${topSignal.action} signal from ${topSignal.strategyId.displayName}",
                evidenceJson = gson.toJson(topSignal),
                nowMs = evaluationTimeMs
            )
        }

        if (aiTrigger != null) {
            val corr = topSignal?.correlationId ?: "ai_${latestBar.closeTimeMs}"
            if (topSignal != null) {
                repository.transitionState(
                    toState = TradeLifecycleState.AI_REVIEW,
                    correlationId = corr,
                    reason = "Requesting Claude analysis (${aiTrigger.name})",
                    nowMs = evaluationTimeMs
                )
            }
            repository.logActivity(
                category = "AI",
                headline = "Requesting Claude analysis (Trigger: ${aiTrigger.name})",
                evidenceJson = """{"trigger":"${aiTrigger.name}","candleCloseMs":${latestBar.closeTimeMs}}""",
                severity = "INFO",
                correlationId = corr,
                nowMs = evaluationTimeMs
            )

            val resolvedAiTrades = repository.getAllJournalEntries().count { it.aiAssisted && it.eventOutcome == "SIMULATED_TRADE_CLOSED" }
            when (val aiRes = aiEngine.requestMarketInterpretation(aiTrigger, cleanCandles, snapshot, repository.getOpenPositions(), resolvedAiTrades, evaluationTimeMs)) {
                is AnthropicIntelligenceEngine.AiResult.Success -> {
                    validatedAi = aiRes.data
                    _latestAiInterpretation.value = validatedAi
                    repository.logActivity(
                        category = "AI",
                        headline = "Validating hypothetical signal: Claude=${validatedAi.classification} (${validatedAi.marketRegime})",
                        evidenceJson = gson.toJson(validatedAi),
                        severity = "INFO",
                        correlationId = corr,
                        nowMs = evaluationTimeMs
                    )
                }
                is AnthropicIntelligenceEngine.AiResult.SuspendedByBudget -> {
                    repository.logActivity(
                        category = "AI",
                        headline = "AI suspended by budget guard (${aiRes.reason}); continuing local quantitative simulation",
                        evidenceJson = """{"reason":"${aiRes.reason}"}""",
                        severity = "WARNING",
                        correlationId = corr,
                        nowMs = evaluationTimeMs
                    )
                }
                is AnthropicIntelligenceEngine.AiResult.MissingCredentials -> {
                    repository.logActivity(
                        category = "AI",
                        headline = "Anthropic API key not configured; operating in local rules-only simulation mode",
                        evidenceJson = """{"mode":"RULES_ONLY"}""",
                        severity = "INFO",
                        correlationId = corr,
                        nowMs = evaluationTimeMs
                    )
                }
                is AnthropicIntelligenceEngine.AiResult.RejectedOutput -> {
                    repository.logActivity(
                        category = "AI",
                        headline = "Rejected invalid AI response: ${aiRes.reason}",
                        evidenceJson = """{"rejection":"${aiRes.reason}"}""",
                        severity = "WARNING",
                        correlationId = corr,
                        nowMs = evaluationTimeMs
                    )
                }
                is AnthropicIntelligenceEngine.AiResult.ApiError -> {
                    repository.logActivity(
                        category = "ERROR",
                        headline = "Claude API error (${aiRes.message}); falling back to deterministic rules engine",
                        evidenceJson = """{"error":"${aiRes.message}"}""",
                        severity = "WARNING",
                        correlationId = corr,
                        nowMs = evaluationTimeMs
                    )
                }
            }
        }

        if (topSignal == null) return@withLock

        // Check if validated AI explicitly contradicts the candidate strategy direction
        if (validatedAi != null && validatedAi.classification != HypotheticalAction.HOLD && validatedAi.classification != topSignal.action) {
            repository.insertJournalEntry(
                JournalEntry(
                    journalId = "JRN-AIREJ-${latestBar.closeTimeMs}",
                    correlationId = topSignal.correlationId,
                    positionId = null,
                    isSimulated = true,
                    eventOutcome = "SIGNAL_REJECTED_AI",
                    symbol = topSignal.symbol,
                    exchange = topSignal.exchange,
                    strategyId = topSignal.strategyId.id,
                    aiAssisted = true,
                    tradingDateIst = NseSessionCalendar.tradingDateIst(latestBar.closeTimeMs),
                    hourIst = NseSessionCalendar.hourIst(latestBar.closeTimeMs),
                    entryTimeMs = latestBar.closeTimeMs,
                    exitTimeMs = null,
                    entryPrice = topSignal.referenceEntryPrice,
                    exitPrice = null,
                    quantity = 0,
                    stopLossPrice = topSignal.stopLossPrice,
                    targetPrice = topSignal.targetPrice,
                    marketRegime = snapshot.regime,
                    indicatorSnapshotJson = gson.toJson(mapOf("close" to snapshot.closePrice, "rsi14" to snapshot.rsi14)),
                    aiInterpretationJson = gson.toJson(validatedAi),
                    riskResultJson = """{"aiContradiction":true}""",
                    estimatedFeesInr = 0.0,
                    grossPnlInr = 0.0,
                    netPnlInr = 0.0,
                    chartSnapshotPath = null,
                    errorsText = null,
                    lessonsNotes = "Signal rejected due to conflicting evidence between ${topSignal.strategyId.displayName} (${topSignal.action}) and AI review (${validatedAi.classification}).",
                    createdAtMs = evaluationTimeMs
                )
            )
            repository.logActivity(
                category = "AI",
                headline = "Signal rejected due to insufficient/conflicting evidence (${topSignal.action} vs AI ${validatedAi.classification})",
                evidenceJson = gson.toJson(validatedAi),
                severity = "WARNING",
                correlationId = topSignal.correlationId,
                nowMs = evaluationTimeMs
            )
            repository.transitionState(
                toState = TradeLifecycleState.MARKET_MONITORING,
                correlationId = topSignal.correlationId,
                reason = "Signal rejected due to AI directional contradiction",
                nowMs = evaluationTimeMs
            )
            return@withLock
        }

        // Step 11: Deterministic Risk Engine Evaluation (Highest Authority!)
        repository.transitionState(
            toState = TradeLifecycleState.RISK_VALIDATION,
            correlationId = topSignal.correlationId,
            reason = "Evaluating deterministic risk constraints",
            nowMs = evaluationTimeMs
        )

        val currentRuntime = repository.getRuntimeState()
        if (!currentRuntime.autonomousEnabled) {
            repository.transitionState(
                toState = TradeLifecycleState.MARKET_MONITORING,
                correlationId = topSignal.correlationId,
                reason = "Autonomous execution paused by user toggle",
                nowMs = evaluationTimeMs
            )
            return@withLock
        }

        val todayIst = NseSessionCalendar.tradingDateIst(latestBar.closeTimeMs)
        val (todayCount, todayLoss) = repository.getTodayTradesCountAndNetLoss(todayIst)
        val riskResult = riskEngine.evaluate(
            signal = topSignal,
            snapshot = snapshot,
            virtualCashInr = currentRuntime.virtualCashInr,
            openPositions = repository.getOpenPositions(),
            todayTradeCount = todayCount,
            todayRealisedLossInr = todayLoss,
            consecutiveLosses = currentRuntime.consecutiveLosses,
            cooldownUntilMs = currentRuntime.cooldownUntilMs,
            emergencyStopActive = currentRuntime.emergencyStopActive,
            alreadyHasOrderForCorrelation = repository.hasOrderForCorrelation(topSignal.correlationId),
            dataFeedMode = currentRuntime.dataFeedMode,
            evaluationTimeMs = evaluationTimeMs
        )

        repository.logActivity(
            category = "RISK",
            headline = if (riskResult.approved) {
                "Risk validation completed: APPROVED (${riskResult.approvedQuantity} qty, R:R ${f1n(riskResult.achievedRiskReward)})"
            } else {
                "Signal rejected due to risk rules: ${riskResult.violations.firstOrNull()}"
            },
            evidenceJson = gson.toJson(riskResult),
            severity = if (riskResult.approved) "SUCCESS" else "WARNING",
            correlationId = topSignal.correlationId,
            nowMs = evaluationTimeMs
        )

        if (!riskResult.approved) {
            repository.insertJournalEntry(
                JournalEntry(
                    journalId = "JRN-RSK-${latestBar.closeTimeMs}",
                    correlationId = topSignal.correlationId,
                    positionId = null,
                    isSimulated = true,
                    eventOutcome = "SIGNAL_REJECTED_RISK",
                    symbol = topSignal.symbol,
                    exchange = topSignal.exchange,
                    strategyId = topSignal.strategyId.id,
                    aiAssisted = validatedAi != null,
                    tradingDateIst = todayIst,
                    hourIst = NseSessionCalendar.hourIst(latestBar.closeTimeMs),
                    entryTimeMs = latestBar.closeTimeMs,
                    exitTimeMs = null,
                    entryPrice = topSignal.referenceEntryPrice,
                    exitPrice = null,
                    quantity = 0,
                    stopLossPrice = topSignal.stopLossPrice,
                    targetPrice = topSignal.targetPrice,
                    marketRegime = snapshot.regime,
                    indicatorSnapshotJson = gson.toJson(mapOf("close" to snapshot.closePrice, "atrPct" to snapshot.atrPercent)),
                    aiInterpretationJson = validatedAi?.let { gson.toJson(it) },
                    riskResultJson = gson.toJson(riskResult),
                    estimatedFeesInr = 0.0,
                    grossPnlInr = 0.0,
                    netPnlInr = 0.0,
                    chartSnapshotPath = null,
                    errorsText = null,
                    lessonsNotes = "Rejected by DeterministicRiskEngine: ${riskResult.violations.joinToString("; ")}",
                    createdAtMs = evaluationTimeMs
                )
            )
            repository.transitionState(
                toState = TradeLifecycleState.MARKET_MONITORING,
                correlationId = topSignal.correlationId,
                reason = "Rejected by deterministic risk rules: ${riskResult.violations.joinToString()}",
                nowMs = evaluationTimeMs
            )
            return@withLock
        }

        // Step 12: Execute Simulated Paper Order
        repository.transitionState(
            toState = TradeLifecycleState.SIMULATED_ORDER,
            correlationId = topSignal.correlationId,
            reason = "Submitting approved SIMULATED paper order",
            nowMs = evaluationTimeMs
        )

        val execOutcome = SimulatedBrokerEngine.createOrExecuteEntryOrder(
            signal = topSignal,
            riskResult = riskResult,
            executionCandle = latestBar,
            aiAssisted = validatedAi != null,
            requireHumanApproval = currentRuntime.requireHumanOrderApproval,
            atrPct = snapshot.atrPercent ?: 0.35,
            nowMs = evaluationTimeMs
        )
        repository.saveSimulatedOrder(execOutcome.order)

        val opened = execOutcome.openedPosition
        if (opened != null) {
            repository.saveSimulatedPosition(opened)
            repository.updateEngineFlags(
                virtualCashInr = currentRuntime.virtualCashInr + execOutcome.cashDeltaInr,
                nowMs = evaluationTimeMs
            )
            repository.transitionState(
                toState = TradeLifecycleState.SIMULATED_POSITION,
                correlationId = opened.correlationId,
                reason = "Simulated position opened (${opened.quantity} ${opened.symbol} @ ₹${f2(opened.entryPrice)})",
                evidenceJson = gson.toJson(opened),
                activePositionId = opened.positionId,
                activeOrderId = execOutcome.order.orderId,
                nowMs = evaluationTimeMs
            )
            repository.logActivity(
                category = "EXECUTION",
                headline = "Simulated position opened: ${opened.side} ${opened.quantity} ${opened.symbol} @ ₹${f2(opened.entryPrice)} [SL ₹${f2(opened.stopLossPrice)} | TP ₹${f2(opened.targetPrice)}]",
                evidenceJson = gson.toJson(opened),
                severity = "SUCCESS",
                correlationId = opened.correlationId,
                nowMs = evaluationTimeMs
            )
        } else if (execOutcome.order.approvalStatus == OrderApprovalStatus.PENDING_HUMAN_REVIEW) {
            repository.logActivity(
                category = "EXECUTION",
                headline = "Simulated order ${execOutcome.order.orderId} staged in Human Approval Review Queue",
                evidenceJson = gson.toJson(execOutcome.order),
                severity = "INFO",
                correlationId = topSignal.correlationId,
                nowMs = evaluationTimeMs
            )
        } else {
            repository.transitionState(
                toState = TradeLifecycleState.MARKET_MONITORING,
                correlationId = topSignal.correlationId,
                reason = "Limit order did not fill on current bar; returning to monitoring",
                nowMs = evaluationTimeMs
            )
        }
    }

    private fun f2(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
    private fun f2n(v: Double?): String = if (v == null) "N/A" else f2(v)
    private fun f1n(v: Double?): String = if (v == null) "N/A" else String.format(java.util.Locale.US, "%.1f", v)
}
