package com.tradeos.ai.data.db

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.tradeos.ai.core.model.ActivityEvent
import com.tradeos.ai.core.model.BudgetStatus
import com.tradeos.ai.core.model.Candle
import com.tradeos.ai.core.model.DataFeedMode
import com.tradeos.ai.core.model.DataSourceTag
import com.tradeos.ai.core.model.EndOfDayReport
import com.tradeos.ai.core.model.EngineRuntimeState
import com.tradeos.ai.core.model.JournalEntry
import com.tradeos.ai.core.model.MarketRegime
import com.tradeos.ai.core.model.OrderApprovalStatus
import com.tradeos.ai.core.model.PositionSide
import com.tradeos.ai.core.model.PositionStatus
import com.tradeos.ai.core.model.SimulatedOrder
import com.tradeos.ai.core.model.SimulatedOrderSide
import com.tradeos.ai.core.model.SimulatedOrderStatus
import com.tradeos.ai.core.model.SimulatedOrderType
import com.tradeos.ai.core.model.SimulatedPosition
import com.tradeos.ai.core.model.StrategyConfig
import com.tradeos.ai.core.model.StrategyId
import com.tradeos.ai.core.model.Timeframe
import com.tradeos.ai.core.model.TradeLifecycleState
import com.tradeos.ai.core.time.NseSessionCalendar

/**
 * Central Persistence Repository for TradeOS AI.
 * Guarantees atomic state transitions, duplicate-order prevention, USD budget ledger accuracy,
 * human-reviewed strategy versioning, journal storage, CSV export, and crash-safe state restoration.
 */
class TradeOsRepository(
    private val sql: SqlDriver,
    private val gson: Gson = Gson()
) {
    companion object {
        const val DEFAULT_VIRTUAL_CAPITAL_INR = 100_000.0
        const val DEFAULT_TOTAL_BUDGET_USD = 5.00
        const val DEFAULT_DAILY_BUDGET_USD = 1.00
        const val DEFAULT_MAX_DAILY_AI_REQUESTS = 40
    }

    init {
        ensureDefaultStateInitialized()
    }

    private fun ensureDefaultStateInitialized() {
        val existing = sql.query("SELECT singleton_id FROM engine_lifecycle_state WHERE singleton_id = 1") {
            it.getInt("singleton_id")
        }
        if (existing.isEmpty()) {
            val now = System.currentTimeMillis()
            sql.execute(
                """
                INSERT INTO engine_lifecycle_state (
                    singleton_id, current_state, active_correlation_id, active_position_id, active_order_id,
                    data_feed_mode, emergency_stop_active, autonomous_enabled, require_human_order_approval,
                    virtual_cash_inr, initial_capital_inr, consecutive_losses, cooldown_until_ms,
                    last_processed_candle_ms, updated_at_ms
                ) VALUES (1, ?, NULL, NULL, NULL, ?, 0, 1, 0, ?, ?, 0, 0, 0, ?)
                """.trimIndent(),
                arrayOf(
                    TradeLifecycleState.MARKET_MONITORING.name,
                    DataFeedMode.HISTORICAL_REPLAY.name,
                    DEFAULT_VIRTUAL_CAPITAL_INR,
                    DEFAULT_VIRTUAL_CAPITAL_INR,
                    now
                )
            )
        }
    }

    // ------------------------------------------------------------------------
    // 1. System Config
    // ------------------------------------------------------------------------
    fun putConfig(key: String, value: String, nowMs: Long = System.currentTimeMillis()) {
        sql.execute(
            """
            INSERT INTO system_config (config_key, config_value, updated_at_ms)
            VALUES (?, ?, ?)
            ON CONFLICT(config_key) DO UPDATE SET config_value = excluded.config_value, updated_at_ms = excluded.updated_at_ms
            """.trimIndent(),
            arrayOf(key, value, nowMs)
        )
    }

    fun getConfig(key: String, defaultValue: String? = null): String? {
        return sql.query(
            "SELECT config_value FROM system_config WHERE config_key = ?",
            arrayOf(key)
        ) { it.getString("config_value") }.firstOrNull() ?: defaultValue
    }

    fun getDoubleConfig(key: String, defaultValue: Double): Double =
        getConfig(key)?.toDoubleOrNull() ?: defaultValue

    fun getIntConfig(key: String, defaultValue: Int): Int =
        getConfig(key)?.toIntOrNull() ?: defaultValue

    // ------------------------------------------------------------------------
    // 2. Candles Persistence
    // ------------------------------------------------------------------------
    fun upsertCandles(candles: List<Candle>) {
        if (candles.isEmpty()) return
        sql.inTransaction {
            for (c in candles) {
                if (!c.isValid()) continue
                sql.execute(
                    """
                    INSERT INTO candles (
                        instrument_token, symbol, exchange, timeframe, open_time_ms, close_time_ms,
                        open_price, high_price, low_price, close_price, volume, data_source, is_complete
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(symbol, exchange, timeframe, open_time_ms) DO UPDATE SET
                        close_time_ms = excluded.close_time_ms,
                        high_price = excluded.high_price,
                        low_price = excluded.low_price,
                        close_price = excluded.close_price,
                        volume = excluded.volume,
                        data_source = excluded.data_source,
                        is_complete = excluded.is_complete
                    """.trimIndent(),
                    arrayOf(
                        c.instrumentToken, c.symbol, c.exchange, c.timeframe.code,
                        c.openTimeMs, c.closeTimeMs, c.open, c.high, c.low, c.close,
                        c.volume, c.dataSource.name, if (c.isComplete) 1 else 0
                    )
                )
            }
        }
    }

    fun loadCompletedCandles(
        symbol: String = "NIFTYBEES",
        exchange: String = "NSE",
        timeframe: Timeframe = Timeframe.M15,
        limit: Int = 300
    ): List<Candle> {
        val rows = sql.query(
            """
            SELECT * FROM candles
            WHERE symbol = ? AND exchange = ? AND timeframe = ? AND is_complete = 1
            ORDER BY open_time_ms DESC LIMIT ?
            """.trimIndent(),
            arrayOf(symbol, exchange, timeframe.code, limit.toString())
        ) { row ->
            Candle(
                instrumentToken = row.getLong("instrument_token"),
                symbol = row.getString("symbol") ?: symbol,
                exchange = row.getString("exchange") ?: exchange,
                timeframe = Timeframe.fromCode(row.getString("timeframe") ?: "15m"),
                openTimeMs = row.getLong("open_time_ms"),
                closeTimeMs = row.getLong("close_time_ms"),
                open = row.getDouble("open_price"),
                high = row.getDouble("high_price"),
                low = row.getDouble("low_price"),
                close = row.getDouble("close_price"),
                volume = row.getLong("volume"),
                dataSource = DataSourceTag.valueOf(row.getString("data_source") ?: DataSourceTag.HISTORICAL_REPLAY.name),
                isComplete = row.getInt("is_complete") == 1
            )
        }
        return rows.reversed()
    }

    // ------------------------------------------------------------------------
    // 3. Deterministic Lifecycle State Machine & Crash Recovery
    // ------------------------------------------------------------------------
    fun getRuntimeState(): EngineRuntimeState {
        ensureDefaultStateInitialized()
        return sql.query("SELECT * FROM engine_lifecycle_state WHERE singleton_id = 1") { r ->
            EngineRuntimeState(
                lifecycleState = TradeLifecycleState.valueOf(r.getString("current_state") ?: TradeLifecycleState.MARKET_MONITORING.name),
                activeCorrelationId = r.getString("active_correlation_id"),
                activePositionId = r.getString("active_position_id"),
                activeOrderId = r.getString("active_order_id"),
                dataFeedMode = DataFeedMode.valueOf(r.getString("data_feed_mode") ?: DataFeedMode.HISTORICAL_REPLAY.name),
                emergencyStopActive = r.getInt("emergency_stop_active") == 1,
                autonomousEnabled = r.getInt("autonomous_enabled") == 1,
                requireHumanOrderApproval = r.getInt("require_human_order_approval") == 1,
                virtualCashInr = r.getDouble("virtual_cash_inr"),
                initialCapitalInr = r.getDouble("initial_capital_inr"),
                consecutiveLosses = r.getInt("consecutive_losses"),
                cooldownUntilMs = r.getLong("cooldown_until_ms"),
                lastProcessedCandleMs = r.getLong("last_processed_candle_ms"),
                updatedAtMs = r.getLong("updated_at_ms")
            )
        }.first()
    }

    fun transitionState(
        toState: TradeLifecycleState,
        correlationId: String,
        reason: String,
        evidenceJson: String = "{}",
        activePositionId: String? = getRuntimeState().activePositionId,
        activeOrderId: String? = getRuntimeState().activeOrderId,
        nowMs: Long = System.currentTimeMillis()
    ) {
        sql.inTransaction {
            val prev = getRuntimeState()
            sql.execute(
                """
                UPDATE engine_lifecycle_state
                SET current_state = ?, active_correlation_id = ?, active_position_id = ?, active_order_id = ?, updated_at_ms = ?
                WHERE singleton_id = 1
                """.trimIndent(),
                arrayOf(toState.name, correlationId, activePositionId, activeOrderId, nowMs)
            )
            sql.execute(
                """
                INSERT INTO lifecycle_transitions (correlation_id, from_state, to_state, reason, evidence_json, transitioned_at_ms)
                VALUES (?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf(correlationId, prev.lifecycleState.name, toState.name, reason, evidenceJson, nowMs)
            )
        }
    }

    fun updateEngineFlags(
        dataFeedMode: DataFeedMode? = null,
        emergencyStopActive: Boolean? = null,
        autonomousEnabled: Boolean? = null,
        requireHumanOrderApproval: Boolean? = null,
        virtualCashInr: Double? = null,
        initialCapitalInr: Double? = null,
        consecutiveLosses: Int? = null,
        cooldownUntilMs: Long? = null,
        lastProcessedCandleMs: Long? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val cur = getRuntimeState()
        sql.execute(
            """
            UPDATE engine_lifecycle_state SET
                data_feed_mode = ?,
                emergency_stop_active = ?,
                autonomous_enabled = ?,
                require_human_order_approval = ?,
                virtual_cash_inr = ?,
                initial_capital_inr = ?,
                consecutive_losses = ?,
                cooldown_until_ms = ?,
                last_processed_candle_ms = ?,
                updated_at_ms = ?
            WHERE singleton_id = 1
            """.trimIndent(),
            arrayOf(
                (dataFeedMode ?: cur.dataFeedMode).name,
                if (emergencyStopActive ?: cur.emergencyStopActive) 1 else 0,
                if (autonomousEnabled ?: cur.autonomousEnabled) 1 else 0,
                if (requireHumanOrderApproval ?: cur.requireHumanOrderApproval) 1 else 0,
                virtualCashInr ?: cur.virtualCashInr,
                initialCapitalInr ?: cur.initialCapitalInr,
                consecutiveLosses ?: cur.consecutiveLosses,
                cooldownUntilMs ?: cur.cooldownUntilMs,
                lastProcessedCandleMs ?: cur.lastProcessedCandleMs,
                nowMs
            )
        )
    }

    // ------------------------------------------------------------------------
    // 4. Simulated Orders & Positions (Duplicate-Free & Strictly Paper)
    // ------------------------------------------------------------------------
    fun hasOrderForCorrelation(correlationId: String): Boolean {
        return sql.query(
            "SELECT order_id FROM simulated_orders WHERE correlation_id = ? LIMIT 1",
            arrayOf(correlationId)
        ) { it.getString("order_id") }.isNotEmpty()
    }

    fun saveSimulatedOrder(order: SimulatedOrder) {
        require(order.isSimulated) { "Real-money orders are prohibited." }
        sql.execute(
            """
            INSERT INTO simulated_orders (
                order_id, correlation_id, is_simulated, symbol, exchange, strategy_id, side, order_type,
                approval_status, order_status, requested_qty, filled_qty, requested_price, average_fill_price,
                slippage_inr, estimated_fees_inr, stop_loss_price, target_price, data_source, rejection_reason,
                created_at_ms, updated_at_ms
            ) VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(order_id) DO UPDATE SET
                approval_status = excluded.approval_status,
                order_status = excluded.order_status,
                filled_qty = excluded.filled_qty,
                average_fill_price = excluded.average_fill_price,
                slippage_inr = excluded.slippage_inr,
                estimated_fees_inr = excluded.estimated_fees_inr,
                rejection_reason = excluded.rejection_reason,
                updated_at_ms = excluded.updated_at_ms
            """.trimIndent(),
            arrayOf(
                order.orderId, order.correlationId, order.symbol, order.exchange, order.strategyId.id,
                order.side.name, order.orderType.name, order.approvalStatus.name, order.orderStatus.name,
                order.requestedQty, order.filledQty, order.requestedPrice, order.averageFillPrice,
                order.slippageInr, order.estimatedFeesInr, order.stopLossPrice, order.targetPrice,
                order.dataSource.name, order.rejectionReason, order.createdAtMs, order.updatedAtMs
            )
        )
    }

    fun getPendingApprovalOrders(): List<SimulatedOrder> =
        queryOrders("WHERE approval_status = 'PENDING_HUMAN_REVIEW' AND order_status = 'PENDING' ORDER BY created_at_ms DESC")

    fun getRecentOrders(limit: Int = 50): List<SimulatedOrder> =
        queryOrders("ORDER BY created_at_ms DESC LIMIT $limit")

    private fun queryOrders(whereAndOrderClause: String, args: Array<String> = emptyArray()): List<SimulatedOrder> {
        return sql.query("SELECT * FROM simulated_orders $whereAndOrderClause", args) { r ->
            SimulatedOrder(
                orderId = r.getString("order_id")!!,
                correlationId = r.getString("correlation_id")!!,
                isSimulated = r.getInt("is_simulated") == 1,
                symbol = r.getString("symbol") ?: "NIFTYBEES",
                exchange = r.getString("exchange") ?: "NSE",
                strategyId = StrategyId.fromId(r.getString("strategy_id") ?: "trend_following"),
                side = SimulatedOrderSide.valueOf(r.getString("side") ?: "BUY"),
                orderType = SimulatedOrderType.valueOf(r.getString("order_type") ?: "MARKET"),
                approvalStatus = OrderApprovalStatus.valueOf(r.getString("approval_status") ?: "AUTO_APPROVED_SIM"),
                orderStatus = SimulatedOrderStatus.valueOf(r.getString("order_status") ?: "PENDING"),
                requestedQty = r.getInt("requested_qty"),
                filledQty = r.getInt("filled_qty"),
                requestedPrice = r.getDouble("requested_price"),
                averageFillPrice = r.getDoubleOrNull("average_fill_price"),
                slippageInr = r.getDouble("slippage_inr"),
                estimatedFeesInr = r.getDouble("estimated_fees_inr"),
                stopLossPrice = r.getDouble("stop_loss_price"),
                targetPrice = r.getDouble("target_price"),
                dataSource = DataSourceTag.valueOf(r.getString("data_source") ?: DataSourceTag.HISTORICAL_REPLAY.name),
                rejectionReason = r.getString("rejection_reason"),
                createdAtMs = r.getLong("created_at_ms"),
                updatedAtMs = r.getLong("updated_at_ms")
            )
        }
    }

    fun saveSimulatedPosition(pos: SimulatedPosition) {
        require(pos.isSimulated) { "Real-money positions are prohibited." }
        sql.execute(
            """
            INSERT INTO simulated_positions (
                position_id, entry_order_id, correlation_id, is_simulated, symbol, exchange, strategy_id,
                ai_assisted, side, status, quantity, entry_price, current_ltp, stop_loss_price, target_price,
                invalidation_level, unrealised_pnl_inr, realised_gross_pnl_inr, estimated_total_fees_inr,
                realised_net_pnl_inr, exit_price, exit_reason, opened_at_ms, closed_at_ms
            ) VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(position_id) DO UPDATE SET
                status = excluded.status,
                current_ltp = excluded.current_ltp,
                stop_loss_price = excluded.stop_loss_price,
                target_price = excluded.target_price,
                unrealised_pnl_inr = excluded.unrealised_pnl_inr,
                realised_gross_pnl_inr = excluded.realised_gross_pnl_inr,
                estimated_total_fees_inr = excluded.estimated_total_fees_inr,
                realised_net_pnl_inr = excluded.realised_net_pnl_inr,
                exit_price = excluded.exit_price,
                exit_reason = excluded.exit_reason,
                closed_at_ms = excluded.closed_at_ms
            """.trimIndent(),
            arrayOf(
                pos.positionId, pos.entryOrderId, pos.correlationId, pos.symbol, pos.exchange,
                pos.strategyId.id, if (pos.aiAssisted) 1 else 0, pos.side.name, pos.status.name,
                pos.quantity, pos.entryPrice, pos.currentLtp, pos.stopLossPrice, pos.targetPrice,
                pos.invalidationLevel, pos.unrealisedPnlInr, pos.realisedGrossPnlInr,
                pos.estimatedTotalFeesInr, pos.realisedNetPnlInr, pos.exitPrice, pos.exitReason,
                pos.openedAtMs, pos.closedAtMs
            )
        )
    }

    fun getOpenPositions(): List<SimulatedPosition> =
        queryPositions("WHERE status = 'OPEN' ORDER BY opened_at_ms DESC")

    fun getAllClosedPositions(): List<SimulatedPosition> =
        queryPositions("WHERE status = 'CLOSED' ORDER BY closed_at_ms ASC")

    fun getTodayTradesCountAndNetLoss(tradingDateIst: String): Pair<Int, Double> {
        val entries = getJournalEntriesByDate(tradingDateIst)
            .filter { it.eventOutcome == "SIMULATED_TRADE_CLOSED" }
        val count = entries.size + getOpenPositions().count {
            NseSessionCalendar.tradingDateIst(it.openedAtMs) == tradingDateIst
        }
        val netPnlSum = entries.sumOf { it.netPnlInr }
        val dailyLoss = if (netPnlSum < 0.0) -netPnlSum else 0.0
        return count to dailyLoss
    }

    private fun queryPositions(clause: String, args: Array<String> = emptyArray()): List<SimulatedPosition> {
        return sql.query("SELECT * FROM simulated_positions $clause", args) { r ->
            SimulatedPosition(
                positionId = r.getString("position_id")!!,
                entryOrderId = r.getString("entry_order_id")!!,
                correlationId = r.getString("correlation_id")!!,
                isSimulated = r.getInt("is_simulated") == 1,
                symbol = r.getString("symbol") ?: "NIFTYBEES",
                exchange = r.getString("exchange") ?: "NSE",
                strategyId = StrategyId.fromId(r.getString("strategy_id") ?: "trend_following"),
                aiAssisted = r.getInt("ai_assisted") == 1,
                side = PositionSide.valueOf(r.getString("side") ?: "LONG"),
                status = PositionStatus.valueOf(r.getString("status") ?: "OPEN"),
                quantity = r.getInt("quantity"),
                entryPrice = r.getDouble("entry_price"),
                currentLtp = r.getDouble("current_ltp"),
                stopLossPrice = r.getDouble("stop_loss_price"),
                targetPrice = r.getDouble("target_price"),
                invalidationLevel = r.getDouble("invalidation_level"),
                unrealisedPnlInr = r.getDouble("unrealised_pnl_inr"),
                realisedGrossPnlInr = r.getDouble("realised_gross_pnl_inr"),
                estimatedTotalFeesInr = r.getDouble("estimated_total_fees_inr"),
                realisedNetPnlInr = r.getDouble("realised_net_pnl_inr"),
                exitPrice = r.getDoubleOrNull("exit_price"),
                exitReason = r.getString("exit_reason"),
                openedAtMs = r.getLong("opened_at_ms"),
                closedAtMs = r.getLongOrNull("closed_at_ms")
            )
        }
    }

    // ------------------------------------------------------------------------
    // 5. Anthropic AI Budget & Ledger
    // ------------------------------------------------------------------------
    fun recordAiRequest(
        requestHash: String,
        triggerReason: String,
        modelId: String,
        symbol: String,
        timeframe: String,
        candleTimestampMs: Long,
        inputTokens: Int,
        outputTokens: Int,
        estimatedCostUsd: Double,
        actualCostUsd: Double,
        cacheHit: Boolean,
        validationStatus: String,
        structuredResponseJson: String?,
        errorMessage: String?,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val dateIst = NseSessionCalendar.tradingDateIst(nowMs)
        sql.execute(
            """
            INSERT INTO ai_requests_ledger (
                request_hash, trigger_reason, model_id, symbol, timeframe, candle_timestamp_ms,
                input_tokens, output_tokens, estimated_cost_usd, actual_cost_usd, cache_hit,
                validation_status, structured_response_json, error_message, trading_date_ist, created_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf(
                requestHash, triggerReason, modelId, symbol, timeframe, candleTimestampMs,
                inputTokens, outputTokens, estimatedCostUsd, actualCostUsd, if (cacheHit) 1 else 0,
                validationStatus, structuredResponseJson, errorMessage, dateIst, nowMs
            )
        )
    }

    fun findCachedValidAiResponse(requestHash: String, maxAgeMs: Long = 15L * 60_000L, nowMs: Long = System.currentTimeMillis()): String? {
        val minCreated = nowMs - maxAgeMs
        return sql.query(
            """
            SELECT structured_response_json FROM ai_requests_ledger
            WHERE request_hash = ? AND validation_status = 'VALID' AND created_at_ms >= ?
            ORDER BY created_at_ms DESC LIMIT 1
            """.trimIndent(),
            arrayOf(requestHash, minCreated.toString())
        ) { it.getString("structured_response_json") }.firstOrNull()
    }

    fun getBudgetStatus(nowMs: Long = System.currentTimeMillis()): BudgetStatus {
        val totalCap = getDoubleConfig("ai_total_budget_usd", DEFAULT_TOTAL_BUDGET_USD)
        val dailyCap = getDoubleConfig("ai_daily_budget_usd", DEFAULT_DAILY_BUDGET_USD)
        val maxDailyReq = getIntConfig("ai_max_daily_requests", DEFAULT_MAX_DAILY_AI_REQUESTS)
        val todayIst = NseSessionCalendar.tradingDateIst(nowMs)

        val totalSpent = sql.query("SELECT COALESCE(SUM(actual_cost_usd), 0.0) AS s FROM ai_requests_ledger WHERE cache_hit = 0") {
            it.getDouble("s")
        }.firstOrNull() ?: 0.0

        val dailyPair = sql.query(
            "SELECT COUNT(*) AS c, COALESCE(SUM(actual_cost_usd), 0.0) AS s FROM ai_requests_ledger WHERE trading_date_ist = ? AND cache_hit = 0",
            arrayOf(todayIst)
        ) { it.getInt("c") to it.getDouble("s") }.firstOrNull() ?: (0 to 0.0)

        val remTotal = (totalCap - totalSpent).coerceAtLeast(0.0)
        val reason = when {
            totalSpent >= totalCap -> "Total AI budget exhausted ($${String.format("%.4f", totalSpent)} / $${String.format("%.2f", totalCap)} USD)"
            dailyPair.second >= dailyCap -> "Daily AI budget reached ($${String.format("%.4f", dailyPair.second)} / $${String.format("%.2f", dailyCap)} USD)"
            dailyPair.first >= maxDailyReq -> "Daily AI request cap reached (${dailyPair.first} / $maxDailyReq requests)"
            else -> null
        }

        return BudgetStatus(
            totalBudgetUsd = totalCap,
            totalSpentUsd = totalSpent,
            remainingTotalUsd = remTotal,
            dailyBudgetUsd = dailyCap,
            dailySpentUsd = dailyPair.second,
            maxDailyRequests = maxDailyReq,
            dailyRequestCount = dailyPair.first,
            isSuspended = reason != null,
            suspensionReason = reason
        )
    }

    // ------------------------------------------------------------------------
    // 6. Trading Journal & CSV Export
    // ------------------------------------------------------------------------
    fun insertJournalEntry(entry: JournalEntry) {
        require(entry.isSimulated) { "Journal entries must be simulated." }
        sql.execute(
            """
            INSERT OR REPLACE INTO trading_journal (
                journal_id, correlation_id, position_id, is_simulated, event_outcome, symbol, exchange,
                strategy_id, ai_assisted, trading_date_ist, hour_ist, entry_time_ms, exit_time_ms,
                entry_price, exit_price, quantity, stop_loss_price, target_price, market_regime,
                indicator_snapshot_json, ai_interpretation_json, risk_result_json, estimated_fees_inr,
                gross_pnl_inr, net_pnl_inr, chart_snapshot_path, errors_text, lessons_notes, created_at_ms
            ) VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf(
                entry.journalId, entry.correlationId, entry.positionId, entry.eventOutcome,
                entry.symbol, entry.exchange, entry.strategyId, if (entry.aiAssisted) 1 else 0,
                entry.tradingDateIst, entry.hourIst, entry.entryTimeMs, entry.exitTimeMs,
                entry.entryPrice, entry.exitPrice, entry.quantity, entry.stopLossPrice, entry.targetPrice,
                entry.marketRegime.name, entry.indicatorSnapshotJson, entry.aiInterpretationJson,
                entry.riskResultJson, entry.estimatedFeesInr, entry.grossPnlInr, entry.netPnlInr,
                entry.chartSnapshotPath, entry.errorsText, entry.lessonsNotes, entry.createdAtMs
            )
        )
    }

    fun getAllJournalEntries(limit: Int = 500): List<JournalEntry> =
        queryJournal("ORDER BY created_at_ms DESC LIMIT $limit")

    fun getJournalEntriesByDate(tradingDateIst: String): List<JournalEntry> =
        queryJournal("WHERE trading_date_ist = ? ORDER BY created_at_ms ASC", arrayOf(tradingDateIst))

    private fun queryJournal(clause: String, args: Array<String> = emptyArray()): List<JournalEntry> {
        return sql.query("SELECT * FROM trading_journal $clause", args) { r ->
            JournalEntry(
                journalId = r.getString("journal_id")!!,
                correlationId = r.getString("correlation_id")!!,
                positionId = r.getString("position_id"),
                isSimulated = r.getInt("is_simulated") == 1,
                eventOutcome = r.getString("event_outcome") ?: "SIMULATED_TRADE_CLOSED",
                symbol = r.getString("symbol") ?: "NIFTYBEES",
                exchange = r.getString("exchange") ?: "NSE",
                strategyId = r.getString("strategy_id") ?: "trend_following",
                aiAssisted = r.getInt("ai_assisted") == 1,
                tradingDateIst = r.getString("trading_date_ist") ?: "",
                hourIst = r.getInt("hour_ist"),
                entryTimeMs = r.getLong("entry_time_ms"),
                exitTimeMs = r.getLongOrNull("exit_time_ms"),
                entryPrice = r.getDoubleOrNull("entry_price"),
                exitPrice = r.getDoubleOrNull("exit_price"),
                quantity = r.getIntOrNull("quantity"),
                stopLossPrice = r.getDoubleOrNull("stop_loss_price"),
                targetPrice = r.getDoubleOrNull("target_price"),
                marketRegime = MarketRegime.valueOf(r.getString("market_regime") ?: MarketRegime.UNCERTAIN.name),
                indicatorSnapshotJson = r.getString("indicator_snapshot_json") ?: "{}",
                aiInterpretationJson = r.getString("ai_interpretation_json"),
                riskResultJson = r.getString("risk_result_json") ?: "{}",
                estimatedFeesInr = r.getDouble("estimated_fees_inr"),
                grossPnlInr = r.getDouble("gross_pnl_inr"),
                netPnlInr = r.getDouble("net_pnl_inr"),
                chartSnapshotPath = r.getString("chart_snapshot_path"),
                errorsText = r.getString("errors_text"),
                lessonsNotes = r.getString("lessons_notes") ?: "",
                createdAtMs = r.getLong("created_at_ms")
            )
        }
    }

    fun exportJournalToCsv(entries: List<JournalEntry> = getAllJournalEntries(1000)): String {
        val sb = StringBuilder()
        sb.appendLine("journal_id,simulated,outcome,trading_date_ist,symbol,exchange,strategy_id,ai_assisted,regime,entry_price,exit_price,qty,stop_loss,target,gross_pnl_inr,estimated_fees_inr,net_pnl_inr,lessons")
        for (e in entries) {
            val safeLesson = e.lessonsNotes.replace("\"", "\"\"")
            sb.appendLine(
                "${e.journalId},SIMULATED_PAPER,${e.eventOutcome},${e.tradingDateIst},${e.symbol},${e.exchange}," +
                    "${e.strategyId},${e.aiAssisted},${e.marketRegime.name},${e.entryPrice ?: ""},${e.exitPrice ?: ""}," +
                    "${e.quantity ?: ""},${e.stopLossPrice ?: ""},${e.targetPrice ?: ""},${String.format("%.2f", e.grossPnlInr)}," +
                    "${String.format("%.2f", e.estimatedFeesInr)},${String.format("%.2f", e.netPnlInr)},\"$safeLesson\""
            )
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------------
    // 7. Strategy Versioning (Human Review Required for AI Hypotheses)
    // ------------------------------------------------------------------------
    fun saveStrategyVersion(config: StrategyConfig, status: String = if (config.enabled) "APPROVED_ACTIVE" else "DISABLED") {
        val regimesJson = gson.toJson(config.compatibleRegimes.map { it.name })
        val paramsJson = gson.toJson(config.parameters)
        sql.execute(
            """
            INSERT OR REPLACE INTO strategy_versions (
                strategy_id, version_number, display_name, status, compatible_regimes_json,
                parameters_json, assumptions_doc, proposed_by, reviewed_by_user, created_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf(
                config.strategyId.id, config.version, config.strategyId.displayName, status,
                regimesJson, paramsJson, config.assumptions, config.proposedBy,
                if (config.reviewedByUser) 1 else 0, System.currentTimeMillis()
            )
        )
    }

    fun loadActiveStrategyConfigs(defaults: List<StrategyConfig>): List<StrategyConfig> {
        val rows = sql.query(
            """
            SELECT * FROM strategy_versions
            WHERE status IN ('APPROVED_ACTIVE', 'DISABLED') AND reviewed_by_user = 1
            ORDER BY version_number DESC
            """.trimIndent()
        ) { r ->
            val id = StrategyId.fromId(r.getString("strategy_id") ?: "")
            val regType = object : TypeToken<List<String>>() {}.type
            val paramType = object : TypeToken<Map<String, Double>>() {}.type
            val regimes = (gson.fromJson<List<String>>(r.getString("compatible_regimes_json") ?: "[]", regType) ?: emptyList())
                .mapNotNull { runCatching { MarketRegime.valueOf(it) }.getOrNull() }
                .toSet()
            val params = gson.fromJson<Map<String, Double>>(r.getString("parameters_json") ?: "{}", paramType) ?: emptyMap()
            StrategyConfig(
                strategyId = id,
                version = r.getInt("version_number"),
                enabled = r.getString("status") == "APPROVED_ACTIVE",
                compatibleRegimes = regimes,
                parameters = params,
                assumptions = r.getString("assumptions_doc") ?: "",
                proposedBy = r.getString("proposed_by") ?: "SYSTEM_DEFAULT",
                reviewedByUser = true
            )
        }
        if (rows.isEmpty()) {
            defaults.forEach { saveStrategyVersion(it) }
            return defaults
        }
        val latestByStrategy = rows.distinctBy { it.strategyId }
        val byMap = latestByStrategy.associateBy { it.strategyId }
        return defaults.map { def -> byMap[def.strategyId] ?: def }
    }

    // ------------------------------------------------------------------------
    // 8. Activity Monitor, EOD Reports & Security Audit Logs
    // ------------------------------------------------------------------------
    fun logActivity(
        category: String,
        headline: String,
        evidenceJson: String = "{}",
        severity: String = "INFO",
        correlationId: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        sql.execute(
            """
            INSERT INTO activity_events (correlation_id, category, headline, evidence_json, severity, created_at_ms)
            VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf(correlationId, category, headline, evidenceJson, severity, nowMs)
        )
    }

    fun getRecentActivity(limit: Int = 100): List<ActivityEvent> {
        return sql.query(
            "SELECT * FROM activity_events ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ) { r ->
            ActivityEvent(
                id = r.getLong("id"),
                correlationId = r.getString("correlation_id"),
                category = r.getString("category") ?: "INFO",
                headline = r.getString("headline") ?: "",
                evidenceJson = r.getString("evidence_json") ?: "{}",
                severity = r.getString("severity") ?: "INFO",
                createdAtMs = r.getLong("created_at_ms")
            )
        }
    }

    fun saveEndOfDayReport(report: EndOfDayReport) {
        sql.execute(
            """
            INSERT OR REPLACE INTO eod_reports (
                report_id, trading_date_ist, symbol, market_behaviour_summary, total_simulated_trades,
                gross_pnl_inr, net_pnl_inr, strategy_breakdown_json, missed_opportunities_json,
                false_signals_json, risk_effectiveness_json, ai_accuracy_score, api_spend_usd,
                technical_failures_json, proposed_backtest_hypotheses_json, created_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf(
                report.reportId, report.tradingDateIst, report.symbol, report.marketBehaviourSummary,
                report.totalSimulatedTrades, report.grossPnlInr, report.netPnlInr,
                report.strategyBreakdownJson, report.missedOpportunitiesJson, report.falseSignalsJson,
                report.riskEffectivenessJson, report.aiAccuracyScore, report.apiSpendUsd,
                report.technicalFailuresJson, report.proposedBacktestHypothesesJson, report.createdAtMs
            )
        )
    }

    fun getEndOfDayReports(limit: Int = 30): List<EndOfDayReport> {
        return sql.query("SELECT * FROM eod_reports ORDER BY trading_date_ist DESC LIMIT ?", arrayOf(limit.toString())) { r ->
            EndOfDayReport(
                reportId = r.getString("report_id")!!,
                tradingDateIst = r.getString("trading_date_ist")!!,
                symbol = r.getString("symbol") ?: "NIFTYBEES",
                marketBehaviourSummary = r.getString("market_behaviour_summary") ?: "",
                totalSimulatedTrades = r.getInt("total_simulated_trades"),
                grossPnlInr = r.getDouble("gross_pnl_inr"),
                netPnlInr = r.getDouble("net_pnl_inr"),
                strategyBreakdownJson = r.getString("strategy_breakdown_json") ?: "{}",
                missedOpportunitiesJson = r.getString("missed_opportunities_json") ?: "[]",
                falseSignalsJson = r.getString("false_signals_json") ?: "[]",
                riskEffectivenessJson = r.getString("risk_effectiveness_json") ?: "{}",
                aiAccuracyScore = r.getDoubleOrNull("ai_accuracy_score"),
                apiSpendUsd = r.getDouble("api_spend_usd"),
                technicalFailuresJson = r.getString("technical_failures_json") ?: "[]",
                proposedBacktestHypothesesJson = r.getString("proposed_backtest_hypotheses_json") ?: "[]",
                createdAtMs = r.getLong("created_at_ms")
            )
        }
    }

    fun logSecurityAudit(actor: String, action: String, status: String, redactedDetail: String, nowMs: Long = System.currentTimeMillis()) {
        sql.execute(
            "INSERT INTO security_audit_logs (actor, action, status, redacted_detail, created_at_ms) VALUES (?, ?, ?, ?, ?)",
            arrayOf(actor, action, status, redactedDetail, nowMs)
        )
    }
}
