package com.tradeos.ai.core.time

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * NSE (National Stock Exchange of India) market session calendar in Asia/Kolkata (IST).
 * Regular equity/ETF trading hours for NIFTYBEES: 09:15 IST to 15:30 IST, Monday–Friday
 * (excluding configured NSE exchange holidays).
 */
object NseSessionCalendar {

    val IST_ZONE: ZoneId = ZoneId.of("Asia/Kolkata")
    val MARKET_OPEN_TIME: LocalTime = LocalTime.of(9, 15, 0)
    val MARKET_CLOSE_TIME: LocalTime = LocalTime.of(15, 30, 0)
    val PRE_OPEN_START: LocalTime = LocalTime.of(9, 0, 0)

    private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'IST'")

    // Major fixed/configured NSE public holidays (extendable via runtime config)
    private val DEFAULT_NSE_HOLIDAYS: Set<LocalDate> = setOf(
        LocalDate.of(2026, 1, 26),  // Republic Day
        LocalDate.of(2026, 3, 3),   // Holi
        LocalDate.of(2026, 4, 3),   // Good Friday
        LocalDate.of(2026, 4, 14),  // Dr. Ambedkar Jayanti
        LocalDate.of(2026, 5, 1),   // Maharashtra Day
        LocalDate.of(2026, 8, 15),  // Independence Day
        LocalDate.of(2026, 10, 2),  // Mahatma Gandhi Jayanti
        LocalDate.of(2026, 11, 9),  // Diwali Balipratipada
        LocalDate.of(2026, 11, 24), // Guru Nanak Jayanti
        LocalDate.of(2026, 12, 25)  // Christmas
    )

    enum class MarketSessionState {
        PRE_OPEN,
        REGULAR_OPEN,
        CLOSING_CUTOFF_WINDOW,
        POST_MARKET_CLOSED,
        WEEKEND_OR_HOLIDAY
    }

    fun toZonedIst(epochMs: Long): ZonedDateTime =
        Instant.ofEpochMilli(epochMs).atZone(IST_ZONE)

    fun formatIst(epochMs: Long): String =
        toZonedIst(epochMs).format(TIMESTAMP_FORMAT)

    fun tradingDateIst(epochMs: Long): String =
        toZonedIst(epochMs).toLocalDate().format(DATE_FORMAT)

    fun hourIst(epochMs: Long): Int =
        toZonedIst(epochMs).hour

    fun isTradingDay(date: LocalDate, extraHolidays: Set<LocalDate> = emptySet()): Boolean {
        if (date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY) {
            return false
        }
        return date !in DEFAULT_NSE_HOLIDAYS && date !in extraHolidays
    }

    fun getSessionState(
        epochMs: Long,
        closingCutoffMinutes: Int = 20,
        extraHolidays: Set<LocalDate> = emptySet()
    ): MarketSessionState {
        val zdt = toZonedIst(epochMs)
        if (!isTradingDay(zdt.toLocalDate(), extraHolidays)) {
            return MarketSessionState.WEEKEND_OR_HOLIDAY
        }
        val time = zdt.toLocalTime()
        val cutoffStart = MARKET_CLOSE_TIME.minusMinutes(closingCutoffMinutes.toLong().coerceAtLeast(1L))
        return when {
            time.isBefore(PRE_OPEN_START) -> MarketSessionState.POST_MARKET_CLOSED
            time.isBefore(MARKET_OPEN_TIME) -> MarketSessionState.PRE_OPEN
            !time.isBefore(MARKET_CLOSE_TIME) -> MarketSessionState.POST_MARKET_CLOSED
            !time.isBefore(cutoffStart) -> MarketSessionState.CLOSING_CUTOFF_WINDOW
            else -> MarketSessionState.REGULAR_OPEN
        }
    }

    fun isMarketOpenForMonitoring(epochMs: Long): Boolean {
        val state = getSessionState(epochMs)
        return state == MarketSessionState.REGULAR_OPEN || state == MarketSessionState.CLOSING_CUTOFF_WINDOW
    }

    fun isEntryPermittedInSession(epochMs: Long, closingCutoffMinutes: Int = 20): Boolean {
        return getSessionState(epochMs, closingCutoffMinutes) == MarketSessionState.REGULAR_OPEN
    }

    /**
     * Aligns an arbitrary epoch timestamp in IST to the NSE session-anchored candle open boundary.
     * NSE opens at 09:15 IST, so 15m bars start at 09:15, 09:30, 09:45... and 1h bars start at 09:15, 10:15...
     */
    fun alignToCandleOpenMs(epochMs: Long, durationMs: Long): Long {
        val zdt = toZonedIst(epochMs)
        if (durationMs >= 24L * 60L * 60_000L) {
            return zdt.toLocalDate().atTime(MARKET_OPEN_TIME).atZone(IST_ZONE).toInstant().toEpochMilli()
        }
        val sessionOpenMs = zdt.toLocalDate().atTime(MARKET_OPEN_TIME).atZone(IST_ZONE).toInstant().toEpochMilli()
        if (epochMs < sessionOpenMs) {
            val delta = sessionOpenMs - epochMs
            val bucketsBack = (delta + durationMs - 1) / durationMs
            return sessionOpenMs - bucketsBack * durationMs
        }
        val elapsedSinceOpen = epochMs - sessionOpenMs
        val bucketIndex = elapsedSinceOpen / durationMs
        return sessionOpenMs + bucketIndex * durationMs
    }
}
