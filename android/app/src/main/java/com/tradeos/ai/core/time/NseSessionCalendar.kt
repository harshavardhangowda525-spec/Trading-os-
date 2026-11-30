package com.tradeos.ai.core.time

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * NSE (National Stock Exchange of India) market session calendar in Asia/Kolkata (IST).
 * Uses zero-overhead `java.util.Calendar` & `TimeZone` (API 1+) instead of API-26 `java.time`
 * so TradeOS AI runs natively on Android 5.0+ (API 21+) without 2 MB desugaring libraries!
 */
object NseSessionCalendar {

    val IST_TIMEZONE: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")
    private const val OPEN_MINUTES = 9 * 60 + 15   // 09:15 IST
    private const val CLOSE_MINUTES = 15 * 60 + 30 // 15:30 IST
    private const val PRE_OPEN_MINUTES = 9 * 60    // 09:00 IST

    // Major NSE exchange holidays formatted as "yyyy-MM-dd"
    private val DEFAULT_NSE_HOLIDAYS: Set<String> = setOf(
        "2026-01-26", // Republic Day
        "2026-03-03", // Holi
        "2026-04-03", // Good Friday
        "2026-04-14", // Dr. Ambedkar Jayanti
        "2026-05-01", // Maharashtra Day
        "2026-08-15", // Independence Day
        "2026-10-02", // Mahatma Gandhi Jayanti
        "2026-11-09", // Diwali Balipratipada
        "2026-11-24", // Guru Nanak Jayanti
        "2026-12-25"  // Christmas
    )

    enum class MarketSessionState {
        PRE_OPEN,
        REGULAR_OPEN,
        CLOSING_CUTOFF_WINDOW,
        POST_MARKET_CLOSED,
        WEEKEND_OR_HOLIDAY
    }

    fun newIstCalendar(epochMs: Long): Calendar =
        Calendar.getInstance(IST_TIMEZONE, Locale.US).apply { timeInMillis = epochMs }

    fun istEpochMs(year: Int, month1Based: Int, day: Int, hour24: Int = 9, minute: Int = 15, second: Int = 0): Long {
        val cal = Calendar.getInstance(IST_TIMEZONE, Locale.US)
        cal.set(Calendar.YEAR, year)
        cal.set(Calendar.MONTH, month1Based - 1)
        cal.set(Calendar.DAY_OF_MONTH, day)
        cal.set(Calendar.HOUR_OF_DAY, hour24)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, second)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    fun formatIst(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'IST'", Locale.US).apply {
            timeZone = IST_TIMEZONE
        }
        return fmt.format(epochMs)
    }

    fun formatKiteQueryParam(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = IST_TIMEZONE
        }
        return fmt.format(epochMs)
    }

    fun tradingDateIst(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = IST_TIMEZONE
        }
        return fmt.format(epochMs)
    }

    fun hourIst(epochMs: Long): Int =
        newIstCalendar(epochMs).get(Calendar.HOUR_OF_DAY)

    fun isTradingDayEpoch(epochMs: Long, extraHolidays: Set<String> = emptySet()): Boolean {
        val cal = newIstCalendar(epochMs)
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return false
        val dateKey = tradingDateIst(epochMs)
        return dateKey !in DEFAULT_NSE_HOLIDAYS && dateKey !in extraHolidays
    }

    fun getSessionState(
        epochMs: Long,
        closingCutoffMinutes: Int = 20,
        extraHolidays: Set<String> = emptySet()
    ): MarketSessionState {
        if (!isTradingDayEpoch(epochMs, extraHolidays)) {
            return MarketSessionState.WEEKEND_OR_HOLIDAY
        }
        val cal = newIstCalendar(epochMs)
        val minutesOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val cutoffStart = CLOSE_MINUTES - closingCutoffMinutes.coerceAtLeast(1)
        return when {
            minutesOfDay < PRE_OPEN_MINUTES -> MarketSessionState.POST_MARKET_CLOSED
            minutesOfDay < OPEN_MINUTES -> MarketSessionState.PRE_OPEN
            minutesOfDay >= CLOSE_MINUTES -> MarketSessionState.POST_MARKET_CLOSED
            minutesOfDay >= cutoffStart -> MarketSessionState.CLOSING_CUTOFF_WINDOW
            else -> MarketSessionState.REGULAR_OPEN
        }
    }

    fun isMarketOpenForMonitoring(epochMs: Long): Boolean {
        val state = getSessionState(epochMs)
        return state == MarketSessionState.REGULAR_OPEN || state == MarketSessionState.CLOSING_CUTOFF_WINDOW
    }

    fun isEntryPermittedInSession(epochMs: Long, closingCutoffMinutes: Int = 20): Boolean =
        getSessionState(epochMs, closingCutoffMinutes) == MarketSessionState.REGULAR_OPEN

    fun sessionCloseMsForDay(epochMs: Long): Long {
        val cal = newIstCalendar(epochMs)
        cal.set(Calendar.HOUR_OF_DAY, 15)
        cal.set(Calendar.MINUTE, 30)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /**
     * Aligns an epoch timestamp in IST to the NSE 09:15 IST session-anchored candle open boundary.
     */
    fun alignToCandleOpenMs(epochMs: Long, durationMs: Long): Long {
        val cal = newIstCalendar(epochMs)
        cal.set(Calendar.HOUR_OF_DAY, 9)
        cal.set(Calendar.MINUTE, 15)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val sessionOpenMs = cal.timeInMillis
        if (durationMs >= 24L * 60L * 60_000L) {
            return sessionOpenMs
        }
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
