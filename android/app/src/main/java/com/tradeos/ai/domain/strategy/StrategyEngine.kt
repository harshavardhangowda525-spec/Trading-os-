package com.tradeos.ai.domain.strategy

import com.tradeos.ai.core.model.Candle
import com.tradeos.ai.core.model.HypotheticalAction
import com.tradeos.ai.core.model.IndicatorSnapshot
import com.tradeos.ai.core.model.MarketRegime
import com.tradeos.ai.core.model.SimulatedOrderType
import com.tradeos.ai.core.model.StrategyConfig
import com.tradeos.ai.core.model.StrategyId
import com.tradeos.ai.core.model.StrategySignal
import com.tradeos.ai.core.model.StructureEvent
import com.tradeos.ai.core.model.TrendDirection
import com.tradeos.ai.data.db.TradeOsRepository
import com.tradeos.ai.domain.quant.QuantIndicatorEngine
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Modular, Versioned Quantitative Strategy Engine (Section 9).
 * - Implements 7 separately configurable research strategies with documented assumptions.
 * - Evaluates regime compatibility explicitly.
 * - Enforces versioned human review: AI hypotheses are stored as `PROPOSED_HYPOTHESIS` and
 *   NEVER overwrite active strategy parameters without explicit user review and approval.
 */
class StrategyEngine(
    private val repository: TradeOsRepository? = null
) {
    companion object {
        fun defaultConfigs(): List<StrategyConfig> = listOf(
            StrategyConfig(
                strategyId = StrategyId.TREND_FOLLOWING,
                version = 1,
                enabled = true,
                compatibleRegimes = setOf(MarketRegime.TRENDING),
                parameters = mapOf("min_adx" to 22.0, "sl_atr_mult" to 1.5, "tp_atr_mult" to 3.0),
                assumptions = "Assumes persistent institutional order flow when EMA9 > EMA20 > EMA50, price holds above session VWAP, and ADX confirms directional trend."
            ),
            StrategyConfig(
                strategyId = StrategyId.SUPPORT_RESISTANCE,
                version = 1,
                enabled = true,
                compatibleRegimes = setOf(MarketRegime.RANGING, MarketRegime.LOW_VOLATILITY, MarketRegime.TRENDING),
                parameters = mapOf("min_touches" to 2.0, "sl_atr_mult" to 1.2, "tp_atr_mult" to 2.4),
                assumptions = "Assumes multi-touch clustered swing zones attract resting liquidity, offering asymmetric invalidation just outside the zone boundary."
            ),
            StrategyConfig(
                strategyId = StrategyId.BREAKOUT,
                version = 1,
                enabled = true,
                compatibleRegimes = setOf(MarketRegime.TRENDING, MarketRegime.HIGH_VOLATILITY),
                parameters = mapOf("min_rvol" to 1.25, "sl_atr_mult" to 1.4, "tp_atr_mult" to 2.8),
                assumptions = "Assumes range expansion accompanied by RVOL >= 1.25x marks genuine participation rather than a low-volume bull/bear trap."
            ),
            StrategyConfig(
                strategyId = StrategyId.PULLBACK,
                version = 1,
                enabled = true,
                compatibleRegimes = setOf(MarketRegime.TRENDING),
                parameters = mapOf("rsi_low" to 40.0, "rsi_high" to 58.0, "sl_atr_mult" to 1.3, "tp_atr_mult" to 2.6),
                assumptions = "Assumes shallow mean-reverting retracements toward EMA20/VWAP within an intact higher-timeframe trend provide favorable R:R entries."
            ),
            StrategyConfig(
                strategyId = StrategyId.MA_CROSSOVER,
                version = 1,
                enabled = true,
                compatibleRegimes = setOf(MarketRegime.TRENDING),
                parameters = mapOf("fast_ema" to 9.0, "slow_ema" to 20.0, "sl_atr_mult" to 1.5, "tp_atr_mult" to 2.8),
                assumptions = "Assumes fresh fast/slow EMA crossovers aligned with positive/negative MACD momentum capture early trend inflections."
            ),
            StrategyConfig(
                strategyId = StrategyId.MTF_CONFIRMATION,
                version = 1,
                enabled = true,
                compatibleRegimes = setOf(MarketRegime.TRENDING, MarketRegime.LOW_VOLATILITY),
                parameters = mapOf("min_alignment" to 0.55, "sl_atr_mult" to 1.4, "tp_atr_mult" to 2.9),
                assumptions = "Assumes signals confirmed across 5m, 15m, 30m, 1h, and Daily timeframes reduce counter-trend whipsaws."
            ),
            StrategyConfig(
                strategyId = StrategyId.MEAN_REVERSION,
                version = 1,
                enabled = true,
                compatibleRegimes = setOf(MarketRegime.RANGING, MarketRegime.LOW_VOLATILITY),
                parameters = mapOf("oversold_rsi" to 34.0, "overbought_rsi" to 66.0, "sl_atr_mult" to 1.2, "tp_atr_mult" to 2.1),
                assumptions = "Assumes stretched deviations outside 2-sigma Bollinger Bands in non-trending regimes revert toward SMA20 / VWAP."
            )
        )
    }

    private val activeConfigs = LinkedHashMap<StrategyId, StrategyConfig>().apply {
        val initial = repository?.loadActiveStrategyConfigs(defaultConfigs()) ?: defaultConfigs()
        initial.forEach { put(it.strategyId, it) }
    }

    fun getActiveConfigs(): List<StrategyConfig> = activeConfigs.values.toList()

    fun isRegimeCompatible(strategyId: StrategyId, regime: MarketRegime): Boolean =
        activeConfigs[strategyId]?.compatibleRegimes?.contains(regime) ?: false

    /**
     * Records an AI-suggested strategy modification strictly as `PROPOSED_HYPOTHESIS` (unreviewed).
     * Does NOT activate or mutate live simulation parameters!
     */
    fun recordAiHypothesisForHumanReview(
        strategyId: StrategyId,
        proposedParams: Map<String, Double>,
        rationaleAssumptions: String
    ): StrategyConfig {
        val current = activeConfigs[strategyId] ?: defaultConfigs().first { it.strategyId == strategyId }
        val draft = current.copy(
            version = current.version + 1,
            enabled = false,
            parameters = proposedParams,
            assumptions = rationaleAssumptions,
            proposedBy = "AI_HYPOTHESIS",
            reviewedByUser = false
        )
        repository?.saveStrategyVersion(draft, status = "PROPOSED_HYPOTHESIS")
        return draft
    }

    /**
     * Explicit human-reviewed strategy update & version increment.
     */
    fun applyUserReviewedConfig(updated: StrategyConfig) {
        val versioned = updated.copy(
            version = (activeConfigs[updated.strategyId]?.version ?: 0) + 1,
            proposedBy = "USER",
            reviewedByUser = true
        )
        activeConfigs[versioned.strategyId] = versioned
        repository?.saveStrategyVersion(versioned, status = if (versioned.enabled) "APPROVED_ACTIVE" else "DISABLED")
    }

    /**
     * Evaluates all enabled strategies against the causal completed candles and indicator snapshot.
     */
    fun evaluateAll(candles: List<Candle>, snapshot: IndicatorSnapshot): List<StrategySignal> {
        if (candles.size < 20) return emptyList()
        val signals = mutableListOf<StrategySignal>()
        for (cfg in activeConfigs.values) {
            if (!cfg.enabled) continue
            val regimeOk = snapshot.regime in cfg.compatibleRegimes
            // Only generate executable signals when the strategy is compatible with the current market regime
            if (!regimeOk) continue

            val signal = when (cfg.strategyId) {
                StrategyId.TREND_FOLLOWING -> evalTrendFollowing(cfg, candles, snapshot)
                StrategyId.SUPPORT_RESISTANCE -> evalSupportResistance(cfg, candles, snapshot)
                StrategyId.BREAKOUT -> evalBreakout(cfg, candles, snapshot)
                StrategyId.PULLBACK -> evalPullback(cfg, candles, snapshot)
                StrategyId.MA_CROSSOVER -> evalMaCrossover(cfg, candles, snapshot)
                StrategyId.MTF_CONFIRMATION -> evalMtfConfirmation(cfg, candles, snapshot)
                StrategyId.MEAN_REVERSION -> evalMeanReversion(cfg, candles, snapshot)
            }
            if (signal != null) {
                signals.add(signal)
            }
        }
        return signals.sortedByDescending { it.riskRewardRatio }
    }

    private fun evalTrendFollowing(cfg: StrategyConfig, candles: List<Candle>, s: IndicatorSnapshot): StrategySignal? {
        val e9 = s.ema9 ?: return null
        val e20 = s.ema20 ?: return null
        val e50 = s.ema50 ?: return null
        val vwap = s.vwap ?: s.closePrice
        val atr = (s.atr14 ?: (s.closePrice * 0.004)).coerceAtLeast(0.15)
        val minAdx = cfg.parameters["min_adx"] ?: 22.0
        if (s.trendStrengthScore < minAdx) return null

        val slMult = cfg.parameters["sl_atr_mult"] ?: 1.5
        val tpMult = cfg.parameters["tp_atr_mult"] ?: 3.0

        if (s.closePrice > vwap && e9 > e20 && e20 > e50 && (s.rsi14 ?: 55.0) in 50.0..72.0) {
            return buildSignal(
                cfg = cfg,
                candle = candles.last(),
                action = HypotheticalAction.BUY,
                orderType = SimulatedOrderType.MARKET,
                entry = s.closePrice,
                sl = roundPaise(s.closePrice - atr * slMult),
                tp = roundPaise(s.closePrice + atr * tpMult),
                invalidation = roundPaise(minOf(e20, s.closePrice - atr * slMult)),
                rationale = "EMA9>EMA20>EMA50 aligned above VWAP with ADX=${f1(s.trendStrengthScore)}."
            )
        }
        if (s.closePrice < vwap && e9 < e20 && e20 < e50 && (s.rsi14 ?: 45.0) in 28.0..50.0) {
            return buildSignal(
                cfg = cfg,
                candle = candles.last(),
                action = HypotheticalAction.SELL,
                orderType = SimulatedOrderType.MARKET,
                entry = s.closePrice,
                sl = roundPaise(s.closePrice + atr * slMult),
                tp = roundPaise(s.closePrice - atr * tpMult),
                invalidation = roundPaise(maxOf(e20, s.closePrice + atr * slMult)),
                rationale = "Bearish EMA9<EMA20<EMA50 stack below VWAP with ADX=${f1(s.trendStrengthScore)}."
            )
        }
        return null
    }

    private fun evalSupportResistance(cfg: StrategyConfig, candles: List<Candle>, s: IndicatorSnapshot): StrategySignal? {
        val latest = candles.last()
        val atr = (s.atr14 ?: (s.closePrice * 0.004)).coerceAtLeast(0.15)
        val minTouches = (cfg.parameters["min_touches"] ?: 2.0).toInt()
        val slMult = cfg.parameters["sl_atr_mult"] ?: 1.2
        val tpMult = cfg.parameters["tp_atr_mult"] ?: 2.4

        val sup = s.supportZones.firstOrNull { it.touches >= minTouches }
        if (sup != null && latest.low <= sup.upperBound && latest.close >= sup.centerPrice && latest.close > latest.open) {
            val sl = roundPaise(sup.lowerBound - atr * 0.5)
            val risk = (latest.close - sl).coerceAtLeast(atr * slMult)
            return buildSignal(
                cfg = cfg,
                candle = latest,
                action = HypotheticalAction.BUY,
                orderType = SimulatedOrderType.LIMIT,
                entry = latest.close,
                sl = roundPaise(latest.close - risk),
                tp = roundPaise(latest.close + risk * (tpMult / slMult)),
                invalidation = sl,
                rationale = "Bullish rejection from support zone ₹${f2(sup.lowerBound)}-₹${f2(sup.upperBound)} (${sup.touches} touches)."
            )
        }

        val res = s.resistanceZones.firstOrNull { it.touches >= minTouches }
        if (res != null && latest.high >= res.lowerBound && latest.close <= res.centerPrice && latest.close < latest.open) {
            val sl = roundPaise(res.upperBound + atr * 0.5)
            val risk = (sl - latest.close).coerceAtLeast(atr * slMult)
            return buildSignal(
                cfg = cfg,
                candle = latest,
                action = HypotheticalAction.SELL,
                orderType = SimulatedOrderType.LIMIT,
                entry = latest.close,
                sl = roundPaise(latest.close + risk),
                tp = roundPaise(latest.close - risk * (tpMult / slMult)),
                invalidation = sl,
                rationale = "Bearish rejection at resistance zone ₹${f2(res.lowerBound)}-₹${f2(res.upperBound)} (${res.touches} touches)."
            )
        }
        return null
    }

    private fun evalBreakout(cfg: StrategyConfig, candles: List<Candle>, s: IndicatorSnapshot): StrategySignal? {
        val latest = candles.last()
        val atr = (s.atr14 ?: (s.closePrice * 0.004)).coerceAtLeast(0.15)
        val rvol = s.relativeVolume ?: 1.0
        val minRvol = cfg.parameters["min_rvol"] ?: 1.25
        val slMult = cfg.parameters["sl_atr_mult"] ?: 1.4
        val tpMult = cfg.parameters["tp_atr_mult"] ?: 2.8

        if (rvol < minRvol) return null
        val ev = s.structure.latestEvent
        val level = s.structure.breakoutLevel ?: s.closePrice

        if (ev == StructureEvent.BULLISH_BREAKOUT || ev == StructureEvent.BULLISH_BOS) {
            return buildSignal(
                cfg = cfg,
                candle = latest,
                action = HypotheticalAction.BUY,
                orderType = SimulatedOrderType.MARKET,
                entry = latest.close,
                sl = roundPaise(minOf(level - atr * 0.4, latest.close - atr * slMult)),
                tp = roundPaise(latest.close + atr * tpMult),
                invalidation = roundPaise(level - atr * 0.25),
                rationale = "Confirmed ${ev.name} above ₹${f2(level)} on RVOL=${f2(rvol)}x."
            )
        }
        if (ev == StructureEvent.BEARISH_BREAKDOWN || ev == StructureEvent.BEARISH_BOS) {
            return buildSignal(
                cfg = cfg,
                candle = latest,
                action = HypotheticalAction.SELL,
                orderType = SimulatedOrderType.MARKET,
                entry = latest.close,
                sl = roundPaise(maxOf(level + atr * 0.4, latest.close + atr * slMult)),
                tp = roundPaise(latest.close - atr * tpMult),
                invalidation = roundPaise(level + atr * 0.25),
                rationale = "Confirmed ${ev.name} below ₹${f2(level)} on RVOL=${f2(rvol)}x."
            )
        }
        return null
    }

    private fun evalPullback(cfg: StrategyConfig, candles: List<Candle>, s: IndicatorSnapshot): StrategySignal? {
        val latest = candles.last()
        val e20 = s.ema20 ?: return null
        val e50 = s.ema50 ?: return null
        val rsi = s.rsi14 ?: return null
        val atr = (s.atr14 ?: (s.closePrice * 0.004)).coerceAtLeast(0.15)
        val rsiLow = cfg.parameters["rsi_low"] ?: 40.0
        val rsiHigh = cfg.parameters["rsi_high"] ?: 58.0
        val slMult = cfg.parameters["sl_atr_mult"] ?: 1.3
        val tpMult = cfg.parameters["tp_atr_mult"] ?: 2.6

        if (e20 > e50 && latest.low <= e20 * 1.002 && latest.close > e20 && latest.close > latest.open && rsi in rsiLow..rsiHigh) {
            return buildSignal(
                cfg = cfg,
                candle = latest,
                action = HypotheticalAction.BUY,
                orderType = SimulatedOrderType.LIMIT,
                entry = latest.close,
                sl = roundPaise(minOf(latest.low - atr * 0.3, latest.close - atr * slMult)),
                tp = roundPaise(latest.close + atr * tpMult),
                invalidation = roundPaise(e50),
                rationale = "Bullish trend pullback held EMA20 (₹${f2(e20)}) with reset RSI=${f1(rsi)}."
            )
        }
        return null
    }

    private fun evalMaCrossover(cfg: StrategyConfig, candles: List<Candle>, s: IndicatorSnapshot): StrategySignal? {
        if (candles.size < 25) return null
        val closes = candles.map { it.close }
        val prevCloses = closes.dropLast(1)
        val fastP = (cfg.parameters["fast_ema"] ?: 9.0).toInt().coerceAtLeast(3)
        val slowP = (cfg.parameters["slow_ema"] ?: 20.0).toInt().coerceAtLeast(fastP + 2)

        val prevFast = QuantIndicatorEngine.computeEma(prevCloses, fastP) ?: return null
        val prevSlow = QuantIndicatorEngine.computeEma(prevCloses, slowP) ?: return null
        val curFast = QuantIndicatorEngine.computeEma(closes, fastP) ?: return null
        val curSlow = QuantIndicatorEngine.computeEma(closes, slowP) ?: return null

        val atr = (s.atr14 ?: (s.closePrice * 0.004)).coerceAtLeast(0.15)
        val slMult = cfg.parameters["sl_atr_mult"] ?: 1.5
        val tpMult = cfg.parameters["tp_atr_mult"] ?: 2.8
        val macdHist = s.macdHistogram ?: 0.0

        if (prevFast <= prevSlow && curFast > curSlow && macdHist >= 0.0) {
            return buildSignal(
                cfg = cfg,
                candle = candles.last(),
                action = HypotheticalAction.BUY,
                orderType = SimulatedOrderType.MARKET,
                entry = s.closePrice,
                sl = roundPaise(s.closePrice - atr * slMult),
                tp = roundPaise(s.closePrice + atr * tpMult),
                invalidation = roundPaise(curSlow - atr * 0.3),
                rationale = "Bullish EMA$fastP/EMA$slowP crossover confirmed by positive MACD histogram."
            )
        }
        if (prevFast >= prevSlow && curFast < curSlow && macdHist <= 0.0) {
            return buildSignal(
                cfg = cfg,
                candle = candles.last(),
                action = HypotheticalAction.SELL,
                orderType = SimulatedOrderType.MARKET,
                entry = s.closePrice,
                sl = roundPaise(s.closePrice + atr * slMult),
                tp = roundPaise(s.closePrice - atr * tpMult),
                invalidation = roundPaise(curSlow + atr * 0.3),
                rationale = "Bearish EMA$fastP/EMA$slowP crossover confirmed by negative MACD histogram."
            )
        }
        return null
    }

    private fun evalMtfConfirmation(cfg: StrategyConfig, candles: List<Candle>, s: IndicatorSnapshot): StrategySignal? {
        val mtf = s.multiTimeframe ?: return null
        val minAlign = cfg.parameters["min_alignment"] ?: 0.55
        if (abs(mtf.alignmentScore) < minAlign) return null

        val atr = (s.atr14 ?: (s.closePrice * 0.004)).coerceAtLeast(0.15)
        val slMult = cfg.parameters["sl_atr_mult"] ?: 1.4
        val tpMult = cfg.parameters["tp_atr_mult"] ?: 2.9

        if (mtf.alignmentScore >= minAlign && s.direction == TrendDirection.BULLISH) {
            return buildSignal(
                cfg = cfg,
                candle = candles.last(),
                action = HypotheticalAction.BUY,
                orderType = SimulatedOrderType.MARKET,
                entry = s.closePrice,
                sl = roundPaise(s.closePrice - atr * slMult),
                tp = roundPaise(s.closePrice + atr * tpMult),
                invalidation = roundPaise(s.closePrice - atr * slMult),
                rationale = "Multi-timeframe alignment score +${f2(mtf.alignmentScore)} across 5m/15m/30m/1h/1D."
            )
        }
        if (mtf.alignmentScore <= -minAlign && s.direction == TrendDirection.BEARISH) {
            return buildSignal(
                cfg = cfg,
                candle = candles.last(),
                action = HypotheticalAction.SELL,
                orderType = SimulatedOrderType.MARKET,
                entry = s.closePrice,
                sl = roundPaise(s.closePrice + atr * slMult),
                tp = roundPaise(s.closePrice - atr * tpMult),
                invalidation = roundPaise(s.closePrice + atr * slMult),
                rationale = "Bearish multi-timeframe alignment ${f2(mtf.alignmentScore)} across 5m/15m/30m/1h/1D."
            )
        }
        return null
    }

    private fun evalMeanReversion(cfg: StrategyConfig, candles: List<Candle>, s: IndicatorSnapshot): StrategySignal? {
        val latest = candles.last()
        val bbLow = s.bollingerLower ?: return null
        val bbMid = s.bollingerMiddle ?: return null
        val bbHigh = s.bollingerUpper ?: return null
        val rsi = s.rsi14 ?: return null
        val atr = (s.atr14 ?: (s.closePrice * 0.004)).coerceAtLeast(0.15)

        val oversold = cfg.parameters["oversold_rsi"] ?: 34.0
        val overbought = cfg.parameters["overbought_rsi"] ?: 66.0
        val slMult = cfg.parameters["sl_atr_mult"] ?: 1.2

        if (latest.low <= bbLow && rsi <= oversold && latest.close > latest.open) {
            val sl = roundPaise(latest.close - atr * slMult)
            val tp = roundPaise(maxOf(bbMid, latest.close + (latest.close - sl) * 1.75))
            return buildSignal(
                cfg = cfg,
                candle = latest,
                action = HypotheticalAction.BUY,
                orderType = SimulatedOrderType.LIMIT,
                entry = latest.close,
                sl = sl,
                tp = tp,
                invalidation = sl,
                rationale = "Mean-reversion bounce off lower Bollinger Band (₹${f2(bbLow)}) with oversold RSI=${f1(rsi)}."
            )
        }
        if (latest.high >= bbHigh && rsi >= overbought && latest.close < latest.open) {
            val sl = roundPaise(latest.close + atr * slMult)
            val tp = roundPaise(minOf(bbMid, latest.close - (sl - latest.close) * 1.75))
            return buildSignal(
                cfg = cfg,
                candle = latest,
                action = HypotheticalAction.SELL,
                orderType = SimulatedOrderType.LIMIT,
                entry = latest.close,
                sl = sl,
                tp = tp,
                invalidation = sl,
                rationale = "Mean-reversion fade at upper Bollinger Band (₹${f2(bbHigh)}) with overbought RSI=${f1(rsi)}."
            )
        }
        return null
    }

    private fun buildSignal(
        cfg: StrategyConfig,
        candle: Candle,
        action: HypotheticalAction,
        orderType: SimulatedOrderType,
        entry: Double,
        sl: Double,
        tp: Double,
        invalidation: Double,
        rationale: String
    ): StrategySignal? {
        val risk = abs(entry - sl)
        val reward = abs(tp - entry)
        if (risk <= 0.01 || reward <= 0.01) return null
        val rr = reward / risk
        val corrId = "sig_${candle.symbol}_${cfg.strategyId.id}_${candle.closeTimeMs}"
        return StrategySignal(
            correlationId = corrId,
            strategyId = cfg.strategyId,
            symbol = candle.symbol,
            exchange = candle.exchange,
            timeframe = candle.timeframe,
            action = action,
            suggestedOrderType = orderType,
            referenceEntryPrice = entry,
            stopLossPrice = sl,
            targetPrice = tp,
            invalidationPrice = invalidation,
            riskRewardRatio = rr,
            regimeCompatible = true,
            rationale = rationale,
            generatedAtCandleCloseMs = candle.closeTimeMs,
            dataSource = candle.dataSource
        )
    }

    private fun roundPaise(v: Double): Double = (v * 100.0).roundToInt() / 100.0
    private fun f1(v: Double): String = String.format(java.util.Locale.US, "%.1f", v)
    private fun f2(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
}
