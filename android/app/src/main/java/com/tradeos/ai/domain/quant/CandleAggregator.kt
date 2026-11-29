package com.tradeos.ai.domain.quant

import com.tradeos.ai.core.model.Candle
import com.tradeos.ai.core.model.DataSourceTag
import com.tradeos.ai.core.model.MarketTick
import com.tradeos.ai.core.model.Timeframe
import com.tradeos.ai.core.time.NseSessionCalendar
import kotlin.math.max
import kotlin.math.min

/**
 * Deterministic Candlestick Constructor & Resampler (Sections 4, 5, 6, 12).
 * - Validates raw market ticks and OHLCV integrity.
 * - Constructs completed candlesticks aligned to NSE 09:15 IST session boundaries.
 * - Strictly separates in-progress (incomplete) bar state from completed bars to prevent look-ahead bias.
 * - Supports deterministic multi-timeframe causal aggregation (e.g., 5m -> 15m, 30m, 1h, 1D).
 */
class CandleAggregator(
    private val instrumentToken: Long,
    private val symbol: String = "NIFTYBEES",
    private val exchange: String = "NSE",
    private val timeframe: Timeframe = Timeframe.M15
) {
    private data class MutableBar(
        val openTimeMs: Long,
        val closeTimeMs: Long,
        var open: Double,
        var high: Double,
        var low: Double,
        var close: Double,
        var volume: Long,
        var lastCumulativeVolume: Long?,
        var source: DataSourceTag
    )

    private var activeBar: MutableBar? = null
    private var lastCompletedCloseMs: Long = -1L

    /**
     * Ingests a validated tick. Returns a newly COMPLETED [Candle] ONLY when a subsequent tick
     * crosses into a new bucket (closing the prior bucket cleanly).
     */
    @Synchronized
    fun onTick(tick: MarketTick): Candle? {
        if (tick.lastPrice <= 0.0 || tick.exchangeTimestampMs <= 0L) {
            return null // Reject malformed tick
        }
        val bucketOpen = NseSessionCalendar.alignToCandleOpenMs(tick.exchangeTimestampMs, timeframe.durationMs)
        val bucketClose = bucketOpen + timeframe.durationMs

        if (bucketClose <= lastCompletedCloseMs) {
            // Out-of-order stale tick belonging to an already finalised bar — ignore to preserve determinism
            return null
        }

        val current = activeBar
        if (current == null) {
            activeBar = MutableBar(
                openTimeMs = bucketOpen,
                closeTimeMs = bucketClose,
                open = tick.lastPrice,
                high = tick.lastPrice,
                low = tick.lastPrice,
                close = tick.lastPrice,
                volume = tick.lastTradedQuantity.coerceAtLeast(0L),
                lastCumulativeVolume = tick.cumulativeVolume.takeIf { it > 0L },
                source = tick.source
            )
            return null
        }

        if (bucketOpen == current.openTimeMs) {
            current.high = max(current.high, tick.lastPrice)
            current.low = min(current.low, tick.lastPrice)
            current.close = tick.lastPrice
            val prevCum = current.lastCumulativeVolume
            val deltaVol = if (prevCum != null && tick.cumulativeVolume >= prevCum) {
                tick.cumulativeVolume - prevCum
            } else {
                tick.lastTradedQuantity.coerceAtLeast(0L)
            }
            current.volume += deltaVol
            if (tick.cumulativeVolume > 0L) {
                current.lastCumulativeVolume = tick.cumulativeVolume
            }
            return null
        }

        if (bucketOpen > current.openTimeMs) {
            val completed = finalizeBar(current)
            lastCompletedCloseMs = completed.closeTimeMs
            activeBar = MutableBar(
                openTimeMs = bucketOpen,
                closeTimeMs = bucketClose,
                open = tick.lastPrice,
                high = tick.lastPrice,
                low = tick.lastPrice,
                close = tick.lastPrice,
                volume = tick.lastTradedQuantity.coerceAtLeast(0L),
                lastCumulativeVolume = tick.cumulativeVolume.takeIf { it > 0L },
                source = tick.source
            )
            return completed
        }

        return null
    }

    /**
     * Explicitly flushes the active bar ONLY if wall-clock / session time has passed its closeTimeMs.
     */
    @Synchronized
    fun flushIfClosed(currentEpochMs: Long): Candle? {
        val current = activeBar ?: return null
        if (currentEpochMs >= current.closeTimeMs) {
            val completed = finalizeBar(current)
            lastCompletedCloseMs = completed.closeTimeMs
            activeBar = null
            return completed
        }
        return null
    }

    @Synchronized
    fun peekIncompleteBar(): Candle? {
        val c = activeBar ?: return null
        return Candle(
            instrumentToken = instrumentToken,
            symbol = symbol,
            exchange = exchange,
            timeframe = timeframe,
            openTimeMs = c.openTimeMs,
            closeTimeMs = c.closeTimeMs,
            open = c.open,
            high = c.high,
            low = c.low,
            close = c.close,
            volume = c.volume,
            dataSource = c.source,
            isComplete = false
        )
    }

    private fun finalizeBar(bar: MutableBar): Candle = Candle(
        instrumentToken = instrumentToken,
        symbol = symbol,
        exchange = exchange,
        timeframe = timeframe,
        openTimeMs = bar.openTimeMs,
        closeTimeMs = bar.closeTimeMs,
        open = bar.open,
        high = bar.high,
        low = bar.low,
        close = bar.close,
        volume = bar.volume,
        dataSource = bar.source,
        isComplete = true
    )

    companion object {
        /**
         * Validates, deduplicates, sorts, and filters ONLY completed candles up to [asOfCloseTimeMs]
         * so downstream quantitative & strategy calculations never suffer from look-ahead bias.
         */
        fun sanitizeCausalCompletedSeries(
            candles: List<Candle>,
            asOfCloseTimeMs: Long = Long.MAX_VALUE
        ): List<Candle> {
            return candles
                .asSequence()
                .filter { it.isComplete && it.isValid() && it.closeTimeMs <= asOfCloseTimeMs }
                .sortedBy { it.openTimeMs }
                .distinctBy { it.openTimeMs }
                .toList()
        }

        /**
         * Causally resamples lower-timeframe completed candles (e.g. 5m or 15m) into higher-timeframe
         * completed candles (30m, 1h, 1D) without exposing any unclosed higher-timeframe bucket.
         */
        fun resampleCompleted(
            baseCandles: List<Candle>,
            targetTimeframe: Timeframe,
            asOfTimeMs: Long
        ): List<Candle> {
            val clean = sanitizeCausalCompletedSeries(baseCandles, asOfTimeMs)
            if (clean.isEmpty()) return emptyList()
            if (clean.first().timeframe == targetTimeframe) return clean

            val grouped = LinkedHashMap<Long, MutableList<Candle>>()
            for (c in clean) {
                val bucketOpen = NseSessionCalendar.alignToCandleOpenMs(c.openTimeMs, targetTimeframe.durationMs)
                grouped.getOrPut(bucketOpen) { mutableListOf() }.add(c)
            }

            val result = mutableListOf<Candle>()
            for ((bucketOpen, bars) in grouped) {
                val bucketClose = if (targetTimeframe == Timeframe.D1) {
                    val date = NseSessionCalendar.toZonedIst(bucketOpen).toLocalDate()
                    date.atTime(NseSessionCalendar.MARKET_CLOSE_TIME)
                        .atZone(NseSessionCalendar.IST_ZONE)
                        .toInstant()
                        .toEpochMilli()
                } else {
                    bucketOpen + targetTimeframe.durationMs
                }

                // Prevent look-ahead bias: include higher-TF bar ONLY if its close boundary has passed!
                if (bucketClose <= asOfTimeMs) {
                    val first = bars.first()
                    result.add(
                        Candle(
                            instrumentToken = first.instrumentToken,
                            symbol = first.symbol,
                            exchange = first.exchange,
                            timeframe = targetTimeframe,
                            openTimeMs = bucketOpen,
                            closeTimeMs = bucketClose,
                            open = first.open,
                            high = bars.maxOf { it.high },
                            low = bars.minOf { it.low },
                            close = bars.last().close,
                            volume = bars.sumOf { it.volume },
                            dataSource = first.dataSource,
                            isComplete = true
                        )
                    )
                }
            }
            return result
        }
    }
}
