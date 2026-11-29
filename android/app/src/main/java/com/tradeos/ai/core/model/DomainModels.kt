package com.tradeos.ai.core.model

/**
 * Canonical domain models for TradeOS AI.
 * Strictly separates market observations, local quantitative calculations,
 * untrusted/validated AI hypotheses, deterministic risk gates, and SIMULATED paper execution.
 */

enum class Timeframe(val code: String, val label: String, val durationMs: Long) {
    M5("5m", "5 Min", 5L * 60_000L),
    M15("15m", "15 Min", 15L * 60_000L),
    M30("30m", "30 Min", 30L * 60_000L),
    H1("1h", "1 Hour", 60L * 60_000L),
    D1("1d", "Daily", 24L * 60L * 60_000L);

    companion object {
        fun fromCode(code: String): Timeframe =
            entries.firstOrNull { it.code.equals(code.trim(), ignoreCase = true) } ?: M15
    }
}

enum class DataFeedMode(val label: String) {
    ZERODHA_LIVE("LIVE ZERODHA KITE"),
    HISTORICAL_REPLAY("HISTORICAL REPLAY (OFFLINE)"),
    OFFLINE_PAUSED("OFFLINE / CREDENTIALS REQUIRED")
}

enum class DataSourceTag {
    ZERODHA_LIVE,
    ZERODHA_HISTORICAL,
    HISTORICAL_REPLAY
}

enum class ConnectionHealth {
    CONNECTED,
    DEGRADED_RECONNECTING,
    SESSION_EXPIRED,
    RATE_LIMITED,
    OFFLINE_REPLAY,
    DISCONNECTED
}

data class InstrumentInfo(
    val instrumentToken: Long,
    val exchangeToken: Long,
    val tradingSymbol: String = "NIFTYBEES",
    val exchange: String = "NSE",
    val name: String = "NIPPON INDIA ETF NIFTY 50 BEES",
    val tickSize: Double = 0.01,
    val lotSize: Int = 1,
    val instrumentType: String = "EQ",
    val resolvedAtMs: Long,
    val source: String
)

data class MarketTick(
    val instrumentToken: Long,
    val symbol: String,
    val lastPrice: Double,
    val lastTradedQuantity: Long,
    val cumulativeVolume: Long,
    val averageTradePrice: Double,
    val exchangeTimestampMs: Long,
    val receivedAtMs: Long,
    val source: DataSourceTag
)

data class Candle(
    val instrumentToken: Long,
    val symbol: String = "NIFTYBEES",
    val exchange: String = "NSE",
    val timeframe: Timeframe = Timeframe.M15,
    val openTimeMs: Long,
    val closeTimeMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Long,
    val dataSource: DataSourceTag = DataSourceTag.HISTORICAL_REPLAY,
    val isComplete: Boolean = true
) {
    fun isValid(): Boolean =
        open > 0.0 &&
            high > 0.0 &&
            low > 0.0 &&
            close > 0.0 &&
            high >= open &&
            high >= close &&
            high >= low &&
            low <= open &&
            low <= close &&
            volume >= 0L &&
            closeTimeMs >= openTimeMs
}

enum class MarketRegime {
    TRENDING,
    RANGING,
    HIGH_VOLATILITY,
    LOW_VOLATILITY,
    UNCERTAIN
}

enum class TrendDirection {
    BULLISH,
    BEARISH,
    NEUTRAL
}

enum class StructureEvent {
    NONE,
    BULLISH_BOS,
    BEARISH_BOS,
    BULLISH_CHOCH,
    BEARISH_CHOCH,
    BULLISH_BREAKOUT,
    BEARISH_BREAKDOWN,
    FALSE_BREAKOUT_BEAR_TRAP,
    FALSE_BREAKOUT_BULL_TRAP
}

data class SwingPivot(
    val price: Double,
    val candleOpenTimeMs: Long,
    val candleCloseTimeMs: Long,
    val isHigh: Boolean
)

data class PriceZone(
    val centerPrice: Double,
    val lowerBound: Double,
    val upperBound: Double,
    val touches: Int,
    val strengthScore: Double,
    val isSupport: Boolean,
    val lastTestedMs: Long
)

data class MarketStructureAnalysis(
    val primaryDirection: TrendDirection,
    val recentSwingHighs: List<SwingPivot>,
    val recentSwingLows: List<SwingPivot>,
    val higherHighs: Boolean,
    val higherLows: Boolean,
    val lowerHighs: Boolean,
    val lowerLows: Boolean,
    val latestEvent: StructureEvent,
    val breakoutLevel: Double?,
    val summary: String
)

data class MultiTimeframeAlignment(
    val m5Direction: TrendDirection,
    val m15Direction: TrendDirection,
    val m30Direction: TrendDirection,
    val h1Direction: TrendDirection,
    val d1Direction: TrendDirection,
    val alignmentScore: Double, // -1.0 (fully bearish) to +1.0 (fully bullish)
    val confirmed: Boolean
)

data class IndicatorSnapshot(
    val symbol: String,
    val timeframe: Timeframe,
    val candleCloseTimeMs: Long,
    val closePrice: Double,
    val ema9: Double?,
    val ema20: Double?,
    val ema50: Double?,
    val ema200: Double?,
    val sma20: Double?,
    val sma50: Double?,
    val rsi14: Double?,
    val macdLine: Double?,
    val macdSignal: Double?,
    val macdHistogram: Double?,
    val vwap: Double?,
    val atr14: Double?,
    val atrPercent: Double?,
    val bollingerUpper: Double?,
    val bollingerMiddle: Double?,
    val bollingerLower: Double?,
    val bollingerBandwidthPct: Double?,
    val relativeVolume: Double?,
    val trendStrengthScore: Double, // 0..100 ADX-style directional efficiency score
    val volatilityClassification: String, // LOW, NORMAL, HIGH, EXTREME
    val regime: MarketRegime,
    val direction: TrendDirection,
    val supportZones: List<PriceZone>,
    val resistanceZones: List<PriceZone>,
    val structure: MarketStructureAnalysis,
    val multiTimeframe: MultiTimeframeAlignment?
)

enum class HypotheticalAction {
    BUY,
    SELL,
    HOLD
}

enum class AiTriggerReason {
    CANDLE_15M_SETUP,
    SUPPORT_RESISTANCE_EVENT,
    MARKET_STRUCTURE_CHANGE,
    THESIS_INVALIDATION,
    END_OF_DAY_REPORT,
    MANUAL_USER_REQUEST
}

data class AiMarketInterpretation(
    val marketRegime: MarketRegime,
    val classification: HypotheticalAction,
    val entryZoneLow: Double?,
    val entryZoneHigh: Double?,
    val invalidationLevel: Double?,
    val illustrativeStopLoss: Double?,
    val illustrativeTarget: Double?,
    val riskAssessment: String,
    val supportingObservations: List<String>,
    val contradictoryObservations: List<String>,
    val dataTimestampMs: Long,
    val invalidationConditions: List<String>,
    val conciseExplanation: String,
    val rawConfidenceEstimate: Double?,
    val confidenceCalibrated: Boolean = false,
    val modelUsed: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val estimatedCostUsd: Double,
    val fromCache: Boolean = false
)

data class BudgetStatus(
    val totalBudgetUsd: Double,
    val totalSpentUsd: Double,
    val remainingTotalUsd: Double,
    val dailyBudgetUsd: Double,
    val dailySpentUsd: Double,
    val maxDailyRequests: Int,
    val dailyRequestCount: Int,
    val isSuspended: Boolean,
    val suspensionReason: String?
)

enum class StrategyId(val id: String, val displayName: String) {
    TREND_FOLLOWING("trend_following", "Trend-Following Simulation"),
    SUPPORT_RESISTANCE("support_resistance", "Support & Resistance Simulation"),
    BREAKOUT("breakout_sim", "Breakout Simulation"),
    PULLBACK("pullback_sim", "Pullback Simulation"),
    MA_CROSSOVER("ma_crossover", "Moving-Average Crossover Simulation"),
    MTF_CONFIRMATION("mtf_confirmation", "Multi-Timeframe Confirmation"),
    MEAN_REVERSION("mean_reversion", "Mean-Reversion Research");

    companion object {
        fun fromId(id: String): StrategyId =
            entries.firstOrNull { it.id == id } ?: TREND_FOLLOWING
    }
}

data class StrategyConfig(
    val strategyId: StrategyId,
    val version: Int,
    val enabled: Boolean,
    val compatibleRegimes: Set<MarketRegime>,
    val parameters: Map<String, Double>,
    val assumptions: String,
    val proposedBy: String = "SYSTEM_DEFAULT",
    val reviewedByUser: Boolean = true
)

data class StrategySignal(
    val correlationId: String,
    val strategyId: StrategyId,
    val symbol: String,
    val exchange: String,
    val timeframe: Timeframe,
    val action: HypotheticalAction,
    val suggestedOrderType: SimulatedOrderType,
    val referenceEntryPrice: Double,
    val stopLossPrice: Double,
    val targetPrice: Double,
    val invalidationPrice: Double,
    val riskRewardRatio: Double,
    val regimeCompatible: Boolean,
    val rationale: String,
    val generatedAtCandleCloseMs: Long,
    val dataSource: DataSourceTag
)

data class RiskConstraints(
    val maxPositionSizePctOfCapital: Double = 0.25, // Max 25% of virtual capital in single ETF position
    val maxPositionValueInr: Double = 25_000.0,
    val maxLossPerTradeInr: Double = 1_000.0,       // 1% of ₹1,00,000
    val maxDailyLossInr: Double = 2_500.0,          // 2.5% daily circuit breaker
    val maxDailyTrades: Int = 6,
    val maxConcurrentPositions: Int = 1,
    val cooldownLossesThreshold: Int = 2,
    val cooldownDurationMinutes: Int = 45,
    val minRiskRewardRatio: Double = 1.6,
    val maxDataStalenessSeconds: Long = 1_200L,     // Reject stale market data (>20 min for 15m bar)
    val maxAllowedAtrPercent: Double = 2.5,         // Excessive volatility gate for NIFTYBEES
    val sessionClosingCutoffMinutesBeforeClose: Int = 20 // Block new entries after 15:10 IST
)

data class RiskCheckResult(
    val approved: Boolean,
    val approvedQuantity: Int,
    val positionValueInr: Double,
    val maxRiskAmountInr: Double,
    val achievedRiskReward: Double,
    val violations: List<String>,
    val evaluatedAtMs: Long
)

enum class SimulatedOrderSide { BUY, SELL }
enum class SimulatedOrderType { MARKET, LIMIT, STOP_LOSS, TARGET }
enum class OrderApprovalStatus {
    AUTO_APPROVED_SIM,
    PENDING_HUMAN_REVIEW,
    HUMAN_APPROVED_SIM,
    HUMAN_REJECTED,
    RISK_REJECTED
}
enum class SimulatedOrderStatus {
    PENDING,
    PARTIALLY_FILLED,
    FILLED,
    CANCELLED,
    REJECTED
}

data class FeeBreakdown(
    val brokerageInr: Double,
    val sttInr: Double,
    val exchangeTxnChargeInr: Double,
    val sebiFeeInr: Double,
    val stampDutyInr: Double,
    val gstInr: Double
) {
    val totalFeesInr: Double
        get() = brokerageInr + sttInr + exchangeTxnChargeInr + sebiFeeInr + stampDutyInr + gstInr
}

data class SimulatedOrder(
    val orderId: String,
    val correlationId: String,
    val isSimulated: Boolean = true,
    val symbol: String = "NIFTYBEES",
    val exchange: String = "NSE",
    val strategyId: StrategyId,
    val side: SimulatedOrderSide,
    val orderType: SimulatedOrderType,
    val approvalStatus: OrderApprovalStatus,
    val orderStatus: SimulatedOrderStatus,
    val requestedQty: Int,
    val filledQty: Int,
    val requestedPrice: Double,
    val averageFillPrice: Double?,
    val slippageInr: Double,
    val estimatedFeesInr: Double,
    val stopLossPrice: Double,
    val targetPrice: Double,
    val dataSource: DataSourceTag,
    val rejectionReason: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long
) {
    init {
        require(isSimulated) { "SECURITY INVARIANT VIOLATION: Real-money orders are strictly forbidden in TradeOS AI." }
    }
}

enum class PositionSide { LONG, SHORT }
enum class PositionStatus { OPEN, CLOSED }

data class SimulatedPosition(
    val positionId: String,
    val entryOrderId: String,
    val correlationId: String,
    val isSimulated: Boolean = true,
    val symbol: String = "NIFTYBEES",
    val exchange: String = "NSE",
    val strategyId: StrategyId,
    val aiAssisted: Boolean,
    val side: PositionSide,
    val status: PositionStatus,
    val quantity: Int,
    val entryPrice: Double,
    val currentLtp: Double,
    val stopLossPrice: Double,
    val targetPrice: Double,
    val invalidationLevel: Double,
    val unrealisedPnlInr: Double,
    val realisedGrossPnlInr: Double = 0.0,
    val estimatedTotalFeesInr: Double = 0.0,
    val realisedNetPnlInr: Double = 0.0,
    val exitPrice: Double? = null,
    val exitReason: String? = null,
    val openedAtMs: Long,
    val closedAtMs: Long? = null
) {
    init {
        require(isSimulated) { "SECURITY INVARIANT VIOLATION: Non-simulated positions cannot exist." }
    }
}

/**
 * Deterministic 9-stage Trade Lifecycle State Machine (Section 12).
 */
enum class TradeLifecycleState {
    MARKET_MONITORING,
    SIGNAL_DETECTED,
    AI_REVIEW,
    RISK_VALIDATION,
    SIMULATED_ORDER,
    SIMULATED_POSITION,
    EXIT,
    JOURNAL,
    PERFORMANCE_REVIEW
}

data class EngineRuntimeState(
    val lifecycleState: TradeLifecycleState,
    val activeCorrelationId: String?,
    val activePositionId: String?,
    val activeOrderId: String?,
    val dataFeedMode: DataFeedMode,
    val emergencyStopActive: Boolean,
    val autonomousEnabled: Boolean,
    val requireHumanOrderApproval: Boolean,
    val virtualCashInr: Double,
    val initialCapitalInr: Double,
    val consecutiveLosses: Int,
    val cooldownUntilMs: Long,
    val lastProcessedCandleMs: Long,
    val updatedAtMs: Long
)

data class ActivityEvent(
    val id: Long = 0,
    val correlationId: String?,
    val category: String,
    val headline: String,
    val evidenceJson: String,
    val severity: String,
    val createdAtMs: Long
)

data class JournalEntry(
    val journalId: String,
    val correlationId: String,
    val positionId: String?,
    val isSimulated: Boolean = true,
    val eventOutcome: String,
    val symbol: String,
    val exchange: String,
    val strategyId: String,
    val aiAssisted: Boolean,
    val tradingDateIst: String,
    val hourIst: Int,
    val entryTimeMs: Long,
    val exitTimeMs: Long?,
    val entryPrice: Double?,
    val exitPrice: Double?,
    val quantity: Int?,
    val stopLossPrice: Double?,
    val targetPrice: Double?,
    val marketRegime: MarketRegime,
    val indicatorSnapshotJson: String,
    val aiInterpretationJson: String?,
    val riskResultJson: String,
    val estimatedFeesInr: Double,
    val grossPnlInr: Double,
    val netPnlInr: Double,
    val chartSnapshotPath: String?,
    val errorsText: String?,
    val lessonsNotes: String,
    val createdAtMs: Long
)

data class PerformanceAnalyticsSummary(
    val totalSimulatedTrades: Int,
    val winningTrades: Int,
    val losingTrades: Int,
    val winRatePct: Double,
    val averageWinNetInr: Double,
    val averageLossNetInr: Double,
    val expectancyNetInr: Double,
    val profitFactorNet: Double,
    val totalGrossPnlInr: Double,
    val totalEstimatedFeesInr: Double,
    val totalNetPnlInr: Double,
    val maxDrawdownInr: Double,
    val maxDrawdownPct: Double,
    val equityCurve: List<Pair<Long, Double>>,
    val strategyPerformance: Map<String, StrategyStats>,
    val hourOfDayNetPnl: Map<Int, Double>,
    val maxConsecutiveLosses: Int,
    val riskRuleViolationsCount: Int,
    val totalApiCostUsd: Double,
    val aiAssistedWinRatePct: Double,
    val rulesOnlyWinRatePct: Double,
    val aiAssistedNetPnlInr: Double,
    val rulesOnlyNetPnlInr: Double,
    val statisticallySufficientSample: Boolean,
    val sampleWarning: String?
)

data class StrategyStats(
    val strategyId: String,
    val trades: Int,
    val winRatePct: Double,
    val grossPnlInr: Double,
    val netPnlInr: Double
)

data class EndOfDayReport(
    val reportId: String,
    val tradingDateIst: String,
    val symbol: String,
    val marketBehaviourSummary: String,
    val totalSimulatedTrades: Int,
    val grossPnlInr: Double,
    val netPnlInr: Double,
    val strategyBreakdownJson: String,
    val missedOpportunitiesJson: String,
    val falseSignalsJson: String,
    val riskEffectivenessJson: String,
    val aiAccuracyScore: Double?,
    val apiSpendUsd: Double,
    val technicalFailuresJson: String,
    val proposedBacktestHypothesesJson: String,
    val createdAtMs: Long
)
