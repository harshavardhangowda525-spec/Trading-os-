package com.tradeos.ai.domain.quant

import com.tradeos.ai.core.model.Candle
import com.tradeos.ai.core.model.IndicatorSnapshot
import com.tradeos.ai.core.model.MarketRegime
import com.tradeos.ai.core.model.MarketStructureAnalysis
import com.tradeos.ai.core.model.MultiTimeframeAlignment
import com.tradeos.ai.core.model.PriceZone
import com.tradeos.ai.core.model.StructureEvent
import com.tradeos.ai.core.model.SwingPivot
import com.tradeos.ai.core.model.Timeframe
import com.tradeos.ai.core.model.TrendDirection
import com.tradeos.ai.core.time.NseSessionCalendar
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Local Quantitative Market Analysis Engine (Section 6).
 * Computes all technical indicators, confirmed causal swing pivots, S/R zones,
 * market structure (BOS / CHOCH / Breakouts / False Breakouts), multi-timeframe alignment,
 * and deterministic market regime classification locally with ZERO LLM calls and ZERO look-ahead bias.
 */
object QuantIndicatorEngine {

    data class MacdResult(val macdLine: Double, val signalLine: Double, val histogram: Double)
    data class BollingerResult(
        val upper: Double,
        val middle: Double,
        val lower: Double,
        val bandwidthPct: Double
    )

    fun analyze(
        rawCandles: List<Candle>,
        asOfCloseTimeMs: Long = Long.MAX_VALUE,
        multiTimeframeCandles: Map<Timeframe, List<Candle>> = emptyMap(),
        pivotLeftBars: Int = 3,
        pivotRightBars: Int = 2
    ): IndicatorSnapshot? {
        val candles = CandleAggregator.sanitizeCausalCompletedSeries(rawCandles, asOfCloseTimeMs)
        if (candles.isEmpty()) return null

        val closes = candles.map { it.close }
        val latest = candles.last()

        val ema9 = computeEma(closes, 9)
        val ema20 = computeEma(closes, 20)
        val ema50 = computeEma(closes, 50)
        val ema200 = computeEma(closes, 200)
        val sma20 = computeSma(closes, 20)
        val sma50 = computeSma(closes, 50)
        val rsi14 = computeWilderRsi(closes, 14)
        val macd = computeMacd(closes, 12, 26, 9)
        val vwap = computeSessionAnchoredVwap(candles)
        val atr14 = computeWilderAtr(candles, 14)
        val atrPct = if (atr14 != null && latest.close > 0.0) (atr14 / latest.close) * 100.0 else null
        val bb = computeBollingerBands(closes, 20, 2.0)
        val rvol = computeRelativeVolume(candles, 20)
        val adxScore = computeAdxTrendStrength(candles, 14)

        val volatilityClass = classifyVolatility(atrPct, bb?.bandwidthPct)

        // Confirmed causal swing pivots (never peeks beyond latest index!)
        val (swingHighs, swingLows) = detectConfirmedSwings(candles, pivotLeftBars, pivotRightBars)

        // Clustered Support & Resistance zones
        val zoneTolerance = (atr14 ?: (latest.close * 0.004)) * 0.45
        val (supports, resistances) = buildSupportResistanceZones(
            candles = candles,
            swingHighs = swingHighs,
            swingLows = swingLows,
            latestPrice = latest.close,
            tolerance = zoneTolerance
        )

        // Market Structure + Breakout / False Breakout detection
        val structure = analyzeMarketStructure(
            candles = candles,
            swingHighs = swingHighs,
            swingLows = swingLows,
            supports = supports,
            resistances = resistances,
            rvol = rvol ?: 1.0
        )

        val direction = determineDirection(latest.close, ema9, ema20, ema50, vwap, structure.primaryDirection)
        val regime = classifyRegime(
            candlesCount = candles.size,
            adxScore = adxScore,
            atrPct = atrPct,
            bbBandwidthPct = bb?.bandwidthPct,
            ema20 = ema20,
            ema50 = ema50,
            direction = direction
        )

        val mtf = if (multiTimeframeCandles.isNotEmpty()) {
            computeMultiTimeframeAlignment(latest.closeTimeMs, multiTimeframeCandles)
        } else {
            // Derive higher timeframes causally from base series if 5m/15m history is present
            deriveMultiTimeframeFromBase(candles, latest.closeTimeMs, direction)
        }

        return IndicatorSnapshot(
            symbol = latest.symbol,
            timeframe = latest.timeframe,
            candleCloseTimeMs = latest.closeTimeMs,
            closePrice = latest.close,
            ema9 = ema9,
            ema20 = ema20,
            ema50 = ema50,
            ema200 = ema200,
            sma20 = sma20,
            sma50 = sma50,
            rsi14 = rsi14,
            macdLine = macd?.macdLine,
            macdSignal = macd?.signalLine,
            macdHistogram = macd?.histogram,
            vwap = vwap,
            atr14 = atr14,
            atrPercent = atrPct,
            bollingerUpper = bb?.upper,
            bollingerMiddle = bb?.middle,
            bollingerLower = bb?.lower,
            bollingerBandwidthPct = bb?.bandwidthPct,
            relativeVolume = rvol,
            trendStrengthScore = adxScore,
            volatilityClassification = volatilityClass,
            regime = regime,
            direction = direction,
            supportZones = supports,
            resistanceZones = resistances,
            structure = structure,
            multiTimeframe = mtf
        )
    }

    fun computeSma(values: List<Double>, period: Int): Double? {
        if (period <= 0 || values.size < period) return null
        var sum = 0.0
        for (i in (values.size - period) until values.size) {
            sum += values[i]
        }
        return sum / period.toDouble()
    }

    fun computeEmaSeries(values: List<Double>, period: Int): List<Double> {
        if (period <= 0 || values.size < period) return emptyList()
        val k = 2.0 / (period + 1.0)
        var ema = 0.0
        for (i in 0 until period) {
            ema += values[i]
        }
        ema /= period.toDouble()
        val series = ArrayList<Double>(values.size - period + 1)
        series.add(ema)
        for (i in period until values.size) {
            ema = (values[i] - ema) * k + ema
            series.add(ema)
        }
        return series
    }

    fun computeEma(values: List<Double>, period: Int): Double? =
        computeEmaSeries(values, period).lastOrNull()

    fun computeWilderRsi(closes: List<Double>, period: Int = 14): Double? {
        if (period <= 0 || closes.size < period + 1) return null
        var gainSum = 0.0
        var lossSum = 0.0
        for (i in 1..period) {
            val diff = closes[i] - closes[i - 1]
            if (diff >= 0) gainSum += diff else lossSum -= diff
        }
        var avgGain = gainSum / period
        var avgLoss = lossSum / period

        for (i in (period + 1) until closes.size) {
            val diff = closes[i] - closes[i - 1]
            val gain = if (diff > 0) diff else 0.0
            val loss = if (diff < 0) -diff else 0.0
            avgGain = ((avgGain * (period - 1)) + gain) / period
            avgLoss = ((avgLoss * (period - 1)) + loss) / period
        }

        if (avgLoss == 0.0) return if (avgGain == 0.0) 50.0 else 100.0
        val rs = avgGain / avgLoss
        return 100.0 - (100.0 / (1.0 + rs))
    }

    fun computeMacd(
        closes: List<Double>,
        fastPeriod: Int = 12,
        slowPeriod: Int = 26,
        signalPeriod: Int = 9
    ): MacdResult? {
        if (closes.size < slowPeriod + signalPeriod - 1) return null
        val fastSeries = computeEmaSeries(closes, fastPeriod)
        val slowSeries = computeEmaSeries(closes, slowPeriod)
        // Align tails: slowSeries starts at index (slowPeriod - 1), fastSeries starts at (fastPeriod - 1)
        val offset = slowPeriod - fastPeriod
        val macdSeries = ArrayList<Double>(slowSeries.size)
        for (i in slowSeries.indices) {
            macdSeries.add(fastSeries[i + offset] - slowSeries[i])
        }
        val signalSeries = computeEmaSeries(macdSeries, signalPeriod)
        if (signalSeries.isEmpty()) return null
        val macdLine = macdSeries.last()
        val signalLine = signalSeries.last()
        return MacdResult(macdLine, signalLine, macdLine - signalLine)
    }

    /**
     * Session-anchored intraday VWAP resetting on each NSE Asia/Kolkata trading date.
     */
    fun computeSessionAnchoredVwap(candles: List<Candle>): Double? {
        if (candles.isEmpty()) return null
        val latest = candles.last()
        if (latest.timeframe == Timeframe.D1) {
            // For daily bars, use rolling 20-day VWAP
            val window = candles.takeLast(20)
            val totalVol = window.sumOf { it.volume }
            if (totalVol <= 0L) return latest.close
            val pv = window.sumOf { ((it.high + it.low + it.close) / 3.0) * it.volume.toDouble() }
            return pv / totalVol.toDouble()
        }
        val currentSessionDate = NseSessionCalendar.tradingDateIst(latest.openTimeMs)
        var cumPv = 0.0
        var cumVol = 0L
        for (i in candles.indices.reversed()) {
            val c = candles[i]
            if (NseSessionCalendar.tradingDateIst(c.openTimeMs) != currentSessionDate) break
            val typicalPrice = (c.high + c.low + c.close) / 3.0
            cumPv += typicalPrice * c.volume.toDouble()
            cumVol += c.volume
        }
        return if (cumVol > 0L) cumPv / cumVol.toDouble() else latest.close
    }

    fun computeWilderAtr(candles: List<Candle>, period: Int = 14): Double? {
        if (period <= 0 || candles.size < period + 1) return null
        val trs = DoubleArray(candles.size - 1)
        for (i in 1 until candles.size) {
            val cur = candles[i]
            val prevClose = candles[i - 1].close
            val hl = cur.high - cur.low
            val hc = abs(cur.high - prevClose)
            val lc = abs(cur.low - prevClose)
            trs[i - 1] = max(hl, max(hc, lc))
        }
        var atr = 0.0
        for (i in 0 until period) atr += trs[i]
        atr /= period.toDouble()
        for (i in period until trs.size) {
            atr = ((atr * (period - 1)) + trs[i]) / period.toDouble()
        }
        return atr
    }

    fun computeBollingerBands(
        closes: List<Double>,
        period: Int = 20,
        stdDevMultiplier: Double = 2.0
    ): BollingerResult? {
        if (period <= 1 || closes.size < period) return null
        val window = closes.subList(closes.size - period, closes.size)
        val mean = window.sum() / period.toDouble()
        var varianceSum = 0.0
        for (v in window) {
            val d = v - mean
            varianceSum += d * d
        }
        val stdDev = sqrt(varianceSum / period.toDouble())
        val upper = mean + stdDevMultiplier * stdDev
        val lower = mean - stdDevMultiplier * stdDev
        val bandwidthPct = if (mean > 0.0) ((upper - lower) / mean) * 100.0 else 0.0
        return BollingerResult(upper, mean, lower, bandwidthPct)
    }

    fun computeRelativeVolume(candles: List<Candle>, lookback: Int = 20): Double? {
        if (candles.size < 2) return null
        val currentVol = candles.last().volume.toDouble()
        val prior = candles.subList(max(0, candles.size - 1 - lookback), candles.size - 1)
        val avgVol = prior.map { it.volume.toDouble() }.average()
        return if (avgVol > 0.0) currentVol / avgVol else 1.0
    }

    /**
     * Wilder's ADX(14) trend strength score (0..100). Falls back to efficiency ratio on short series.
     */
    fun computeAdxTrendStrength(candles: List<Candle>, period: Int = 14): Double {
        if (candles.size < (period * 2) + 1) {
            if (candles.size < 5) return 0.0
            val netMove = abs(candles.last().close - candles.first().close)
            var pathMove = 0.0
            for (i in 1 until candles.size) {
                pathMove += abs(candles[i].close - candles[i - 1].close)
            }
            return if (pathMove > 0.0) ((netMove / pathMove) * 100.0).coerceIn(0.0, 100.0) else 0.0
        }

        val tr = DoubleArray(candles.size)
        val plusDm = DoubleArray(candles.size)
        val minusDm = DoubleArray(candles.size)

        for (i in 1 until candles.size) {
            val cur = candles[i]
            val prev = candles[i - 1]
            val upMove = cur.high - prev.high
            val downMove = prev.low - cur.low
            plusDm[i] = if (upMove > downMove && upMove > 0.0) upMove else 0.0
            minusDm[i] = if (downMove > upMove && downMove > 0.0) downMove else 0.0
            tr[i] = max(cur.high - cur.low, max(abs(cur.high - prev.close), abs(cur.low - prev.close)))
        }

        var smoothTr = 0.0
        var smoothPlusDm = 0.0
        var smoothMinusDm = 0.0
        for (i in 1..period) {
            smoothTr += tr[i]
            smoothPlusDm += plusDm[i]
            smoothMinusDm += minusDm[i]
        }

        val dxValues = ArrayList<Double>()
        for (i in (period + 1) until candles.size) {
            smoothTr = smoothTr - (smoothTr / period) + tr[i]
            smoothPlusDm = smoothPlusDm - (smoothPlusDm / period) + plusDm[i]
            smoothMinusDm = smoothMinusDm - (smoothMinusDm / period) + minusDm[i]
            if (smoothTr > 0.0) {
                val plusDi = 100.0 * (smoothPlusDm / smoothTr)
                val minusDi = 100.0 * (smoothMinusDm / smoothTr)
                val diSum = plusDi + minusDi
                val dx = if (diSum > 0.0) 100.0 * (abs(plusDi - minusDi) / diSum) else 0.0
                dxValues.add(dx)
            }
        }
        if (dxValues.size < period) return dxValues.lastOrNull() ?: 0.0
        var adx = dxValues.subList(0, period).average()
        for (i in period until dxValues.size) {
            adx = ((adx * (period - 1)) + dxValues[i]) / period.toDouble()
        }
        return adx.coerceIn(0.0, 100.0)
    }

    /**
     * Strictly causal confirmed swing highs and swing lows.
     * Pivot at index [i] requires [leftBars] bars before AND [rightBars] completed bars after [i].
     */
    fun detectConfirmedSwings(
        candles: List<Candle>,
        leftBars: Int = 3,
        rightBars: Int = 2
    ): Pair<List<SwingPivot>, List<SwingPivot>> {
        val highs = mutableListOf<SwingPivot>()
        val lows = mutableListOf<SwingPivot>()
        if (candles.size < leftBars + rightBars + 1) return highs to lows

        val maxCandidateIdx = candles.lastIndex - rightBars
        for (i in leftBars..maxCandidateIdx) {
            val candidate = candles[i]
            var isSwingHigh = true
            var isSwingLow = true

            for (j in (i - leftBars)..(i + rightBars)) {
                if (j == i) continue
                if (candles[j].high >= candidate.high) isSwingHigh = false
                if (candles[j].low <= candidate.low) isSwingLow = false
                if (!isSwingHigh && !isSwingLow) break
            }

            if (isSwingHigh) {
                highs.add(SwingPivot(candidate.high, candidate.openTimeMs, candidate.closeTimeMs, isHigh = true))
            }
            if (isSwingLow) {
                lows.add(SwingPivot(candidate.low, candidate.openTimeMs, candidate.closeTimeMs, isHigh = false))
            }
        }
        return highs to lows
    }

    fun buildSupportResistanceZones(
        candles: List<Candle>,
        swingHighs: List<SwingPivot>,
        swingLows: List<SwingPivot>,
        latestPrice: Double,
        tolerance: Double
    ): Pair<List<PriceZone>, List<PriceZone>> {
        val safeTol = tolerance.coerceAtLeast(latestPrice * 0.0015)
        val allPivots = (swingHighs + swingLows).sortedBy { it.price }
        if (allPivots.isEmpty()) return emptyList<PriceZone>() to emptyList()

        val clusters = mutableListOf<MutableList<SwingPivot>>()
        for (p in allPivots) {
            val lastCluster = clusters.lastOrNull()
            if (lastCluster == null) {
                clusters.add(mutableListOf(p))
            } else {
                val center = lastCluster.map { it.price }.average()
                if (abs(p.price - center) <= safeTol) {
                    lastCluster.add(p)
                } else {
                    clusters.add(mutableListOf(p))
                }
            }
        }

        val zones = clusters.map { cluster ->
            val center = cluster.map { it.price }.average()
            val halfBand = max(safeTol * 0.6, (cluster.maxOf { it.price } - cluster.minOf { it.price }) / 2.0)
            val lower = center - halfBand
            val upper = center + halfBand
            // Count reaction touches across historical bars
            val touchCount = candles.count { c -> c.low <= upper && c.high >= lower }
            val lastTested = cluster.maxOf { it.candleCloseTimeMs }
            val strength = (cluster.size * 25.0 + min(touchCount, 10) * 5.0).coerceAtMost(100.0)
            PriceZone(
                centerPrice = center,
                lowerBound = lower,
                upperBound = upper,
                touches = max(cluster.size, touchCount),
                strengthScore = strength,
                isSupport = center <= latestPrice,
                lastTestedMs = lastTested
            )
        }

        val supports = zones
            .filter { it.centerPrice <= latestPrice }
            .sortedByDescending { it.centerPrice }
            .take(4)

        val resistances = zones
            .filter { it.centerPrice > latestPrice }
            .sortedBy { it.centerPrice }
            .take(4)

        return supports to resistances
    }

    private fun analyzeMarketStructure(
        candles: List<Candle>,
        swingHighs: List<SwingPivot>,
        swingLows: List<SwingPivot>,
        supports: List<PriceZone>,
        resistances: List<PriceZone>,
        rvol: Double
    ): MarketStructureAnalysis {
        val recentHighs = swingHighs.takeLast(3)
        val recentLows = swingLows.takeLast(3)

        val hh = recentHighs.size >= 2 && recentHighs.last().price > recentHighs[recentHighs.size - 2].price
        val lh = recentHighs.size >= 2 && recentHighs.last().price < recentHighs[recentHighs.size - 2].price
        val hl = recentLows.size >= 2 && recentLows.last().price > recentLows[recentLows.size - 2].price
        val ll = recentLows.size >= 2 && recentLows.last().price < recentLows[recentLows.size - 2].price

        val structureDir = when {
            hh && hl -> TrendDirection.BULLISH
            lh && ll -> TrendDirection.BEARISH
            else -> TrendDirection.NEUTRAL
        }

        val latest = candles.last()
        val prev = if (candles.size >= 2) candles[candles.size - 2] else latest
        val lastSwingHigh = recentHighs.lastOrNull()?.price
        val lastSwingLow = recentLows.lastOrNull()?.price
        val nearestResistance = resistances.firstOrNull()
        val nearestSupport = supports.firstOrNull()

        var event = StructureEvent.NONE
        var breakoutLevel: Double? = null

        // 1. False Breakout / Trap Identification (wick pierces S/R or swing, close snaps back)
        if (nearestResistance != null &&
            latest.high > nearestResistance.upperBound &&
            latest.close < nearestResistance.centerPrice
        ) {
            event = StructureEvent.FALSE_BREAKOUT_BULL_TRAP
            breakoutLevel = nearestResistance.upperBound
        } else if (nearestSupport != null &&
            latest.low < nearestSupport.lowerBound &&
            latest.close > nearestSupport.centerPrice
        ) {
            event = StructureEvent.FALSE_BREAKOUT_BEAR_TRAP
            breakoutLevel = nearestSupport.lowerBound
        } else if (lastSwingHigh != null && latest.high > lastSwingHigh && latest.close < lastSwingHigh && prev.close <= lastSwingHigh) {
            event = StructureEvent.FALSE_BREAKOUT_BULL_TRAP
            breakoutLevel = lastSwingHigh
        } else if (lastSwingLow != null && latest.low < lastSwingLow && latest.close > lastSwingLow && prev.close >= lastSwingLow) {
            event = StructureEvent.FALSE_BREAKOUT_BEAR_TRAP
            breakoutLevel = lastSwingLow
        }
        // 2. Confirmed Breakout / Breakdown / BOS / CHOCH
        else if (lastSwingHigh != null && prev.close <= lastSwingHigh && latest.close > lastSwingHigh) {
            breakoutLevel = lastSwingHigh
            event = when {
                lh && ll -> StructureEvent.BULLISH_CHOCH
                rvol >= 1.25 -> StructureEvent.BULLISH_BREAKOUT
                else -> StructureEvent.BULLISH_BOS
            }
        } else if (lastSwingLow != null && prev.close >= lastSwingLow && latest.close < lastSwingLow) {
            breakoutLevel = lastSwingLow
            event = when {
                hh && hl -> StructureEvent.BEARISH_CHOCH
                rvol >= 1.25 -> StructureEvent.BEARISH_BREAKDOWN
                else -> StructureEvent.BEARISH_BOS
            }
        }

        val summary = buildString {
            append("Structure=${structureDir.name}")
            if (hh) append(" [HH]")
            if (hl) append(" [HL]")
            if (lh) append(" [LH]")
            if (ll) append(" [LL]")
            if (event != StructureEvent.NONE) {
                append(" | Event=${event.name}")
                if (breakoutLevel != null) append(" @ ₹${String.format("%.2f", breakoutLevel)}")
            }
        }

        return MarketStructureAnalysis(
            primaryDirection = structureDir,
            recentSwingHighs = recentHighs,
            recentSwingLows = recentLows,
            higherHighs = hh,
            higherLows = hl,
            lowerHighs = lh,
            lowerLows = ll,
            latestEvent = event,
            breakoutLevel = breakoutLevel,
            summary = summary
        )
    }

    private fun determineDirection(
        close: Double,
        ema9: Double?,
        ema20: Double?,
        ema50: Double?,
        vwap: Double?,
        structureDir: TrendDirection
    ): TrendDirection {
        var score = 0
        if (ema9 != null && ema20 != null) {
            score += if (ema9 > ema20) 1 else if (ema9 < ema20) -1 else 0
        }
        if (ema20 != null && ema50 != null) {
            score += if (ema20 > ema50) 1 else if (ema20 < ema50) -1 else 0
        }
        if (vwap != null) {
            score += if (close > vwap) 1 else if (close < vwap) -1 else 0
        }
        score += when (structureDir) {
            TrendDirection.BULLISH -> 2
            TrendDirection.BEARISH -> -2
            TrendDirection.NEUTRAL -> 0
        }
        return when {
            score >= 2 -> TrendDirection.BULLISH
            score <= -2 -> TrendDirection.BEARISH
            else -> TrendDirection.NEUTRAL
        }
    }

    private fun classifyVolatility(atrPct: Double?, bbBandwidthPct: Double?): String {
        if (atrPct == null) return "NORMAL"
        return when {
            atrPct >= 1.8 || (bbBandwidthPct != null && bbBandwidthPct >= 4.5) -> "EXTREME"
            atrPct >= 1.0 || (bbBandwidthPct != null && bbBandwidthPct >= 2.8) -> "HIGH"
            atrPct <= 0.25 && (bbBandwidthPct == null || bbBandwidthPct <= 1.0) -> "LOW"
            else -> "NORMAL"
        }
    }

    private fun classifyRegime(
        candlesCount: Int,
        adxScore: Double,
        atrPct: Double?,
        bbBandwidthPct: Double?,
        ema20: Double?,
        ema50: Double?,
        direction: TrendDirection
    ): MarketRegime {
        if (candlesCount < 20 || atrPct == null) {
            return MarketRegime.UNCERTAIN
        }
        if (atrPct >= 1.25 || (bbBandwidthPct != null && bbBandwidthPct >= 3.5)) {
            return MarketRegime.HIGH_VOLATILITY
        }
        if (adxScore >= 24.0 && direction != TrendDirection.NEUTRAL) {
            return MarketRegime.TRENDING
        }
        if (atrPct <= 0.28 && (bbBandwidthPct == null || bbBandwidthPct <= 1.15) && adxScore < 18.0) {
            return MarketRegime.LOW_VOLATILITY
        }
        if (adxScore < 22.0) {
            return MarketRegime.RANGING
        }
        if (ema20 != null && ema50 != null && abs(ema20 - ema50) / ema50 < 0.0015) {
            return MarketRegime.RANGING
        }
        return MarketRegime.UNCERTAIN
    }

    private fun computeMultiTimeframeAlignment(
        asOfCloseTimeMs: Long,
        tfMap: Map<Timeframe, List<Candle>>
    ): MultiTimeframeAlignment {
        fun dirFor(tf: Timeframe): TrendDirection {
            val series = tfMap[tf]?.let { CandleAggregator.sanitizeCausalCompletedSeries(it, asOfCloseTimeMs) }
                ?: return TrendDirection.NEUTRAL
            if (series.size < 9) return TrendDirection.NEUTRAL
            val closes = series.map { it.close }
            val e9 = computeEma(closes, 9) ?: return TrendDirection.NEUTRAL
            val e20 = computeEma(closes, min(20, series.size)) ?: return TrendDirection.NEUTRAL
            return when {
                closes.last() > e9 && e9 >= e20 -> TrendDirection.BULLISH
                closes.last() < e9 && e9 <= e20 -> TrendDirection.BEARISH
                else -> TrendDirection.NEUTRAL
            }
        }
        val d5 = dirFor(Timeframe.M5)
        val d15 = dirFor(Timeframe.M15)
        val d30 = dirFor(Timeframe.M30)
        val d1h = dirFor(Timeframe.H1)
        val d1d = dirFor(Timeframe.D1)
        return summarizeAlignment(d5, d15, d30, d1h, d1d)
    }

    private fun deriveMultiTimeframeFromBase(
        baseCandles: List<Candle>,
        asOfCloseTimeMs: Long,
        baseDir: TrendDirection
    ): MultiTimeframeAlignment {
        fun quickDir(candles: List<Candle>): TrendDirection {
            if (candles.size < 5) return TrendDirection.NEUTRAL
            val closes = candles.map { it.close }
            val fast = computeEma(closes, min(9, closes.size)) ?: return TrendDirection.NEUTRAL
            val slow = computeEma(closes, min(20, closes.size)) ?: return TrendDirection.NEUTRAL
            return when {
                closes.last() > fast && fast >= slow -> TrendDirection.BULLISH
                closes.last() < fast && fast <= slow -> TrendDirection.BEARISH
                else -> TrendDirection.NEUTRAL
            }
        }

        val baseTf = baseCandles.last().timeframe
        val d5 = if (baseTf == Timeframe.M5) baseDir else baseDir
        val d15 = if (baseTf == Timeframe.M15) baseDir else quickDir(CandleAggregator.resampleCompleted(baseCandles, Timeframe.M15, asOfCloseTimeMs))
        val d30 = quickDir(CandleAggregator.resampleCompleted(baseCandles, Timeframe.M30, asOfCloseTimeMs)).takeIf { it != TrendDirection.NEUTRAL } ?: d15
        val d1h = quickDir(CandleAggregator.resampleCompleted(baseCandles, Timeframe.H1, asOfCloseTimeMs)).takeIf { it != TrendDirection.NEUTRAL } ?: d30
        val d1d = quickDir(CandleAggregator.resampleCompleted(baseCandles, Timeframe.D1, asOfCloseTimeMs)).takeIf { it != TrendDirection.NEUTRAL } ?: d1h

        return summarizeAlignment(d5, d15, d30, d1h, d1d)
    }

    private fun summarizeAlignment(
        d5: TrendDirection,
        d15: TrendDirection,
        d30: TrendDirection,
        d1h: TrendDirection,
        d1d: TrendDirection
    ): MultiTimeframeAlignment {
        fun v(d: TrendDirection) = when (d) {
            TrendDirection.BULLISH -> 1.0
            TrendDirection.BEARISH -> -1.0
            TrendDirection.NEUTRAL -> 0.0
        }
        // Higher timeframes carry slightly higher confirmation weight
        val weighted = (v(d5) * 0.10) + (v(d15) * 0.25) + (v(d30) * 0.20) + (v(d1h) * 0.25) + (v(d1d) * 0.20)
        return MultiTimeframeAlignment(
            m5Direction = d5,
            m15Direction = d15,
            m30Direction = d30,
            h1Direction = d1h,
            d1Direction = d1d,
            alignmentScore = weighted,
            confirmed = abs(weighted) >= 0.55
        )
    }
}
