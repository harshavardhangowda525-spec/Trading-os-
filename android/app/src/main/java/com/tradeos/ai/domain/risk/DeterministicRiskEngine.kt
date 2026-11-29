package com.tradeos.ai.domain.risk

import com.tradeos.ai.core.model.DataFeedMode
import com.tradeos.ai.core.model.HypotheticalAction
import com.tradeos.ai.core.model.IndicatorSnapshot
import com.tradeos.ai.core.model.RiskCheckResult
import com.tradeos.ai.core.model.RiskConstraints
import com.tradeos.ai.core.model.SimulatedPosition
import com.tradeos.ai.core.model.StrategySignal
import com.tradeos.ai.core.time.NseSessionCalendar
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/**
 * Deterministic Risk Management Engine (Section 10).
 *
 * AUTHORITY GUARANTEE:
 * - Has strictly higher authority than both the Claude AI engine and the Strategy engine.
 * - Rejects any hypothetical trade violating configured risk limits regardless of AI confidence.
 * - Enforces Emergency Stop immediately.
 * - Strictly prohibits martingale sizing, loss-chasing, or uncapped capital exposure.
 */
class DeterministicRiskEngine(
    @Volatile var constraints: RiskConstraints = RiskConstraints()
) {
    fun evaluate(
        signal: StrategySignal,
        snapshot: IndicatorSnapshot,
        virtualCashInr: Double,
        openPositions: List<SimulatedPosition>,
        todayTradeCount: Int,
        todayRealisedLossInr: Double,
        consecutiveLosses: Int,
        cooldownUntilMs: Long,
        emergencyStopActive: Boolean,
        alreadyHasOrderForCorrelation: Boolean,
        dataFeedMode: DataFeedMode,
        evaluationTimeMs: Long
    ): RiskCheckResult {
        val violations = mutableListOf<String>()

        // 1. Emergency Stop check (highest priority)
        if (emergencyStopActive) {
            violations.add("EMERGENCY_STOP_ACTIVE: All new simulation activity is suspended.")
        }

        // 2. Duplicate order prevention
        if (alreadyHasOrderForCorrelation) {
            violations.add("DUPLICATE_SIGNAL: Order for correlationId=${signal.correlationId} already exists.")
        }

        // 3. Action & geometry sanity check
        if (signal.action == HypotheticalAction.HOLD) {
            violations.add("NON_DIRECTIONAL_SIGNAL: Action is HOLD.")
        }
        if (signal.action == HypotheticalAction.BUY && (signal.stopLossPrice >= signal.referenceEntryPrice || signal.targetPrice <= signal.referenceEntryPrice)) {
            violations.add("INVALID_BUY_GEOMETRY: Stop-loss must be below entry and target above entry.")
        }
        if (signal.action == HypotheticalAction.SELL && (signal.stopLossPrice <= signal.referenceEntryPrice || signal.targetPrice >= signal.referenceEntryPrice)) {
            violations.add("INVALID_SELL_GEOMETRY: Stop-loss must be above entry and target below entry.")
        }

        // 4. Stale data rejection (enforced in LIVE mode; in deterministic replay, evaluationTimeMs aligns to bar close)
        val stalenessMs = evaluationTimeMs - signal.generatedAtCandleCloseMs
        if (stalenessMs < 0L) {
            violations.add("FUTURE_TIMESTAMP_BIAS: Signal timestamp exceeds evaluation clock.")
        } else if (dataFeedMode == DataFeedMode.ZERODHA_LIVE && stalenessMs > constraints.maxDataStalenessSeconds * 1000L) {
            violations.add("STALE_MARKET_DATA: Candle age ${stalenessMs / 1000}s exceeds limit ${constraints.maxDataStalenessSeconds}s.")
        }

        // 5. NSE Session & Closing Window Restrictions (09:15 IST to 15:30 IST minus cutoff)
        if (!NseSessionCalendar.isEntryPermittedInSession(signal.generatedAtCandleCloseMs, constraints.sessionClosingCutoffMinutesBeforeClose)) {
            val state = NseSessionCalendar.getSessionState(signal.generatedAtCandleCloseMs, constraints.sessionClosingCutoffMinutesBeforeClose)
            violations.add("SESSION_WINDOW_RESTRICTED: Market state is $state (entries blocked in closing cutoff or outside NSE hours).")
        }

        // 6. Cooldown after consecutive losses
        if (evaluationTimeMs < cooldownUntilMs) {
            violations.add("LOSS_COOLDOWN_ACTIVE: Cooldown active after $consecutiveLosses consecutive losses.")
        }

        // 7. Maximum daily loss & daily trade count
        if (todayRealisedLossInr >= constraints.maxDailyLossInr) {
            violations.add("MAX_DAILY_LOSS_REACHED: Today's net loss ₹${f2(todayRealisedLossInr)} >= limit ₹${f2(constraints.maxDailyLossInr)}.")
        }
        if (todayTradeCount >= constraints.maxDailyTrades) {
            violations.add("MAX_DAILY_TRADES_REACHED: Today's count $todayTradeCount >= limit ${constraints.maxDailyTrades}.")
        }

        // 8. Maximum concurrent positions
        if (openPositions.size >= constraints.maxConcurrentPositions) {
            violations.add("MAX_CONCURRENT_POSITIONS: Open positions (${openPositions.size}) >= limit (${constraints.maxConcurrentPositions}).")
        }

        // 9. Minimum acceptable risk-to-reward ratio
        val riskPerShare = abs(signal.referenceEntryPrice - signal.stopLossPrice)
        val rewardPerShare = abs(signal.targetPrice - signal.referenceEntryPrice)
        val rr = if (riskPerShare > 0.0) rewardPerShare / riskPerShare else 0.0
        if (rr < constraints.minRiskRewardRatio) {
            violations.add("INSUFFICIENT_RISK_REWARD: R:R ${f2(rr)} < minimum ${f2(constraints.minRiskRewardRatio)}.")
        }

        // 10. Excessive volatility gate
        val atrPct = snapshot.atrPercent ?: 0.0
        if (atrPct > constraints.maxAllowedAtrPercent) {
            violations.add("EXCESSIVE_VOLATILITY: ATR% ${f2(atrPct)}% exceeds cap ${f2(constraints.maxAllowedAtrPercent)}%.")
        }

        // 11. Deterministic Position Sizing (Fixed Risk + Capital Cap — NEVER Martingale!)
        if (virtualCashInr <= signal.referenceEntryPrice || riskPerShare <= 0.0) {
            violations.add("INSUFFICIENT_VIRTUAL_CAPITAL: Available virtual cash ₹${f2(virtualCashInr)} cannot fund entry.")
            return RiskCheckResult(false, 0, 0.0, 0.0, rr, violations, evaluationTimeMs)
        }

        val maxAllocationByPct = virtualCashInr * constraints.maxPositionSizePctOfCapital
        val maxNotionalAllowed = min(min(maxAllocationByPct, constraints.maxPositionValueInr), virtualCashInr * 0.98)
        val qtyByNotional = floor(maxNotionalAllowed / signal.referenceEntryPrice).toInt()
        val qtyByRisk = floor(constraints.maxLossPerTradeInr / riskPerShare).toInt()
        val approvedQty = min(qtyByNotional, qtyByRisk).coerceAtLeast(0)

        if (approvedQty <= 0) {
            violations.add(
                "ZERO_APPROVED_SIZE: Per-share risk ₹${f2(riskPerShare)} or notional cap prevents >=1 share within max trade loss ₹${f2(constraints.maxLossPerTradeInr)}."
            )
        }

        val positionVal = approvedQty * signal.referenceEntryPrice
        val totalRisk = approvedQty * riskPerShare

        return RiskCheckResult(
            approved = violations.isEmpty() && approvedQty > 0,
            approvedQuantity = if (violations.isEmpty()) approvedQty else 0,
            positionValueInr = if (violations.isEmpty()) positionVal else 0.0,
            maxRiskAmountInr = if (violations.isEmpty()) totalRisk else 0.0,
            achievedRiskReward = rr,
            violations = violations,
            evaluatedAtMs = evaluationTimeMs
        )
    }

    private fun f2(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
}
