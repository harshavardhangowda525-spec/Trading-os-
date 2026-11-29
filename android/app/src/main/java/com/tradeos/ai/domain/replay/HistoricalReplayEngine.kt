package com.tradeos.ai.domain.replay

import com.google.gson.Gson
import com.tradeos.ai.core.model.Candle
import com.tradeos.ai.core.model.DataFeedMode
import com.tradeos.ai.core.model.JournalEntry
import com.tradeos.ai.core.model.PerformanceAnalyticsSummary
import com.tradeos.ai.core.model.RiskConstraints
import com.tradeos.ai.core.model.SimulatedPosition
import com.tradeos.ai.core.model.StrategyConfig
import com.tradeos.ai.core.model.StrategyId
import com.tradeos.ai.core.time.NseSessionCalendar
import com.tradeos.ai.domain.ai.AnthropicIntelligenceEngine
import com.tradeos.ai.domain.analytics.PerformanceAnalyticsEngine
import com.tradeos.ai.domain.broker.SimulatedBrokerEngine
import com.tradeos.ai.domain.quant.CandleAggregator
import com.tradeos.ai.domain.quant.QuantIndicatorEngine
import com.tradeos.ai.domain.risk.DeterministicRiskEngine
import com.tradeos.ai.domain.strategy.StrategyEngine

/**
 * Deterministic Historical Replay, Walk-Forward, & In-Sample / Out-Of-Sample Backtesting Engine (Section 17).
 *
 * ZERO LOOK-AHEAD GUARANTEE:
 * - At step index `i`, ONLY `candles.subList(0, i + 1)` is passed to `QuantIndicatorEngine`, `StrategyEngine`,
 *   `DeterministicRiskEngine`, and `SimulatedBrokerEngine`. Future bars `(i+1..lastIndex)` are physically
 *   inaccessible during step `i`.
 * - Runs 100% locally WITHOUT Claude API requests by default ($0.00 API cost).
 * - Calculates pre-flight estimated USD cost if optional AI-assisted replay is considered.
 */
class HistoricalReplayEngine(
    private val gson: Gson = Gson()
) {
    data class ExperimentConfig(
        val experimentId: String,
        val initialCapitalInr: Double = 100_000.0,
        val riskConstraints: RiskConstraints = RiskConstraints(),
        val strategyConfigs: List<StrategyConfig> = StrategyEngine.defaultConfigs(),
        val inSampleRatio: Double = 0.70,
        val walkForwardWindows: Int = 3,
        val enableAiAssistance: Boolean = false,
        val aiModelIdForEstimate: String = "claude-haiku"
    )

    data class BacktestResult(
        val config: ExperimentConfig,
        val barsProcessed: Int,
        val finalVirtualCashInr: Double,
        val summary: PerformanceAnalyticsSummary,
        val journalEntries: List<JournalEntry>,
        val estimatedAiCostUsdIfEnabled: Double
    )

    data class WalkForwardComparison(
        val inSampleResult: BacktestResult,
        val outOfSampleResult: BacktestResult,
        val windowSummaries: List<PerformanceAnalyticsSummary>,
        val strategyLeaderboard: Map<StrategyId, PerformanceAnalyticsSummary>
    )

    /**
     * Estimates Anthropic API cost BEFORE starting an optional AI-assisted backtest (Section 17).
     */
    fun estimateAiAssistedReplayCostUsd(candlesCount: Int, modelId: String = "claude-haiku"): Double {
        // Event-driven gate fires on roughly ~22% of 15m bars (~550 input + 350 output tokens each)
        val estimatedInvocations = (candlesCount * 0.22).toInt().coerceAtLeast(1)
        return AnthropicIntelligenceEngine.estimateCostUsd(modelId, 550, 350) * estimatedInvocations
    }

    /**
     * Interactive Stateful Playback Controller supporting Pause, Resume, Speed Control, and Candle-by-Candle Step.
     */
    class PlaybackSession(
         rawCandles: List<Candle>,
        val config: ExperimentConfig = ExperimentConfig("interactive_replay")
    ) {
        private val sortedCandles = CandleAggregator.sanitizeCausalCompletedSeries(rawCandles)
        var currentIndex: Int = (minOf(20, sortedCandles.size) - 1).coerceAtLeast(0)
            private set
        var isPaused: Boolean = true
        var speedMultiplier: Int = 1 // 1x, 5x, 20x

        var virtualCashInr: Double = config.initialCapitalInr
            private set
        val openPositions = mutableListOf<SimulatedPosition>()
        val journal = mutableListOf<JournalEntry>()
        private val executedCorrelations = HashSet<String>()
        private var consecutiveLosses = 0
        private var cooldownUntilMs = 0L

        private val strategyEngine = StrategyEngine(null).apply {
            config.strategyConfigs.forEach { applyUserReviewedConfig(it) }
        }
        private val riskEngine = DeterministicRiskEngine(config.riskConstraints)
        private val gson = Gson()

        fun hasNext(): Boolean = currentIndex < sortedCandles.lastIndex
        fun totalBars(): Int = sortedCandles.size
        fun visibleCandles(): List<Candle> =
            if (sortedCandles.isEmpty()) emptyList() else sortedCandles.subList(0, currentIndex + 1)

        /**
         * Advances replay by exactly 1 completed candle without exposing future bars.
         */
        fun stepForwardOneCandle(): Candle? {
            if (!hasNext()) return null
            currentIndex++
            val causalSlice = sortedCandles.subList(0, currentIndex + 1)
            val bar = causalSlice.last()
            val snapshot = QuantIndicatorEngine.analyze(causalSlice, asOfCloseTimeMs = bar.closeTimeMs) ?: return bar

            val isSessionEnd = NseSessionCalendar.getSessionState(bar.closeTimeMs) ==
                NseSessionCalendar.MarketSessionState.POST_MARKET_CLOSED

            // 1. Evaluate open simulated positions first (SL / Target / EOD square-off)
            val iter = openPositions.iterator()
            while (iter.hasNext()) {
                val pos = iter.next()
                val outcome = SimulatedBrokerEngine.evaluateOpenPositionOnCandle(
                    position = pos,
                    candle = bar,
                    forceSessionSquareOff = isSessionEnd,
                    atrPct = snapshot.atrPercent ?: 0.35
                )
                if (outcome.closed) {
                    iter.remove()
                    virtualCashInr += outcome.cashReturnedInr
                    val closed = outcome.updatedPosition
                    if (closed.realisedNetPnlInr <= 0.0) {
                        consecutiveLosses++
                        if (consecutiveLosses >= config.riskConstraints.cooldownLossesThreshold) {
                            cooldownUntilMs = bar.closeTimeMs + config.riskConstraints.cooldownDurationMinutes * 60_000L
                        }
                    } else {
                        consecutiveLosses = 0
                    }
                    journal.add(
                        JournalEntry(
                            journalId = "JRN-RPL-${closed.positionId}",
                            correlationId = closed.correlationId,
                            positionId = closed.positionId,
                            isSimulated = true,
                            eventOutcome = "SIMULATED_TRADE_CLOSED",
                            symbol = closed.symbol,
                            exchange = closed.exchange,
                            strategyId = closed.strategyId.id,
                            aiAssisted = false,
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
                            indicatorSnapshotJson = gson.toJson(mapOf("rsi14" to snapshot.rsi14, "adx" to snapshot.trendStrengthScore)),
                            aiInterpretationJson = null,
                            riskResultJson = """{"approved":true,"mode":"HISTORICAL_REPLAY"}""",
                            estimatedFeesInr = closed.estimatedTotalFeesInr,
                            grossPnlInr = closed.realisedGrossPnlInr,
                            netPnlInr = closed.realisedNetPnlInr,
                            chartSnapshotPath = null,
                            errorsText = null,
                            lessonsNotes = "Replay exit via ${closed.exitReason} in ${snapshot.regime} regime.",
                            createdAtMs = bar.closeTimeMs
                        )
                    )
                } else {
                    val idx = openPositions.indexOf(pos)
                    if (idx >= 0) openPositions[idx] = outcome.updatedPosition
                }
            }

            // 2. Evaluate strategy candidates on causal slice
            val candidates = strategyEngine.evaluateAll(causalSlice, snapshot)
            val top = candidates.firstOrNull() ?: return bar

            val todayIst = NseSessionCalendar.tradingDateIst(bar.closeTimeMs)
            val todayTrades = journal.count { it.tradingDateIst == todayIst && it.eventOutcome == "SIMULATED_TRADE_CLOSED" } +
                openPositions.count { NseSessionCalendar.tradingDateIst(it.openedAtMs) == todayIst }
            val todayNet = journal.filter { it.tradingDateIst == todayIst && it.eventOutcome == "SIMULATED_TRADE_CLOSED" }.sumOf { it.netPnlInr }
            val todayLoss = if (todayNet < 0.0) -todayNet else 0.0

            val risk = riskEngine.evaluate(
                signal = top,
                snapshot = snapshot,
                virtualCashInr = virtualCashInr,
                openPositions = openPositions,
                todayTradeCount = todayTrades,
                todayRealisedLossInr = todayLoss,
                consecutiveLosses = consecutiveLosses,
                cooldownUntilMs = cooldownUntilMs,
                emergencyStopActive = false,
                alreadyHasOrderForCorrelation = top.correlationId in executedCorrelations,
                dataFeedMode = DataFeedMode.HISTORICAL_REPLAY,
                evaluationTimeMs = bar.closeTimeMs
            )

            if (risk.approved) {
                val exec = SimulatedBrokerEngine.createOrExecuteEntryOrder(
                    signal = top,
                    riskResult = risk,
                    executionCandle = bar,
                    aiAssisted = false,
                    requireHumanApproval = false,
                    atrPct = snapshot.atrPercent ?: 0.35,
                    nowMs = bar.closeTimeMs
                )
                executedCorrelations.add(top.correlationId)
                if (exec.openedPosition != null) {
                    virtualCashInr += exec.cashDeltaInr
                    openPositions.add(exec.openedPosition)
                }
            } else {
                journal.add(
                    JournalEntry(
                        journalId = "JRN-REJ-${bar.closeTimeMs}",
                        correlationId = top.correlationId,
                        positionId = null,
                        isSimulated = true,
                        eventOutcome = "SIGNAL_REJECTED_RISK",
                        symbol = top.symbol,
                        exchange = top.exchange,
                        strategyId = top.strategyId.id,
                        aiAssisted = false,
                        tradingDateIst = todayIst,
                        hourIst = NseSessionCalendar.hourIst(bar.closeTimeMs),
                        entryTimeMs = bar.closeTimeMs,
                        exitTimeMs = null,
                        entryPrice = top.referenceEntryPrice,
                        exitPrice = null,
                        quantity = 0,
                        stopLossPrice = top.stopLossPrice,
                        targetPrice = top.targetPrice,
                        marketRegime = snapshot.regime,
                        indicatorSnapshotJson = "{}",
                        aiInterpretationJson = null,
                        riskResultJson = gson.toJson(risk),
                        estimatedFeesInr = 0.0,
                        grossPnlInr = 0.0,
                        netPnlInr = 0.0,
                        chartSnapshotPath = null,
                        errorsText = null,
                        lessonsNotes = "Rejected by RiskEngine: ${risk.violations.joinToString("; ")}",
                        createdAtMs = bar.closeTimeMs
                    )
                )
            }
            return bar
        }
    }

    fun runDeterministicBacktest(candles: List<Candle>, config: ExperimentConfig = ExperimentConfig("backtest_default")): BacktestResult {
        val session = PlaybackSession(candles, config)
        while (session.hasNext()) {
            session.stepForwardOneCandle()
        }
        val summary = PerformanceAnalyticsEngine.compute(
            journalEntries = session.journal,
            initialCapitalInr = config.initialCapitalInr,
            totalApiSpendUsd = 0.0
        )
        return BacktestResult(
            config = config,
            barsProcessed = session.totalBars(),
            finalVirtualCashInr = session.virtualCashInr,
            summary = summary,
            journalEntries = session.journal,
            estimatedAiCostUsdIfEnabled = estimateAiAssistedReplayCostUsd(session.totalBars(), config.aiModelIdForEstimate)
        )
    }

    /**
     * Runs In-Sample vs Out-of-Sample split, Walk-Forward window evaluation, and per-strategy comparison.
     */
    fun runWalkForwardAndComparison(
        rawCandles: List<Candle>,
        baseConfig: ExperimentConfig = ExperimentConfig("walk_forward_suite")
    ): WalkForwardComparison {
        val clean = CandleAggregator.sanitizeCausalCompletedSeries(rawCandles)
        val splitIdx = (clean.size * baseConfig.inSampleRatio).toInt().coerceIn(25, (clean.size - 25).coerceAtLeast(25))
        val inSampleBars = clean.take(splitIdx)
        val outOfSampleBars = if (splitIdx < clean.size) clean.subList((splitIdx - 20).coerceAtLeast(0), clean.size) else clean

        val inSampleRes = runDeterministicBacktest(inSampleBars, baseConfig.copy(experimentId = "in_sample"))
        val outSampleRes = runDeterministicBacktest(outOfSampleBars, baseConfig.copy(experimentId = "out_of_sample"))

        val windowCount = baseConfig.walkForwardWindows.coerceAtLeast(2)
        val chunkSize = (clean.size / windowCount).coerceAtLeast(25)
        val windowSummaries = (0 until windowCount).mapNotNull { w ->
            val start = (w * chunkSize).coerceAtMost((clean.size - 25).coerceAtLeast(0))
            val end = if (w == windowCount - 1) clean.size else ((w + 1) * chunkSize).coerceAtMost(clean.size)
            if (end - start < 22) null
            else runDeterministicBacktest(clean.subList(start, end), baseConfig.copy(experimentId = "wf_$w")).summary
        }

        // Individual strategy comparison
        val allDefs = StrategyEngine.defaultConfigs()
        val leaderboard = LinkedHashMap<StrategyId, PerformanceAnalyticsSummary>()
        for (target in StrategyId.entries) {
            val isolated = allDefs.map { it.copy(enabled = it.strategyId == target) }
            val res = runDeterministicBacktest(clean, baseConfig.copy(experimentId = "iso_${target.id}", strategyConfigs = isolated))
            leaderboard[target] = res.summary
        }

        return WalkForwardComparison(
            inSampleResult = inSampleRes,
            outOfSampleResult = outSampleRes,
            windowSummaries = windowSummaries,
            strategyLeaderboard = leaderboard
        )
    }
}
