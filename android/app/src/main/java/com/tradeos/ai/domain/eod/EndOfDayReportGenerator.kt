package com.tradeos.ai.domain.eod

import com.google.gson.Gson
import com.tradeos.ai.core.model.Candle
import com.tradeos.ai.core.model.EndOfDayReport
import com.tradeos.ai.core.model.JournalEntry
import com.tradeos.ai.core.time.NseSessionCalendar
import com.tradeos.ai.data.db.TradeOsRepository
import com.tradeos.ai.domain.quant.QuantIndicatorEngine
import kotlin.math.abs

/**
 * End-of-Day Intelligence Report Generator (Section 20).
 * Synthesizes session market behaviour, gross vs net simulated returns, strategy breakdown,
 * missed hypothetical opportunities, false signals, risk-rule effectiveness, AI prediction accuracy,
 * API spend, technical incidents, and backtest hypotheses — WITHOUT auto-deploying parameter changes.
 */
class EndOfDayReportGenerator(
    private val repository: TradeOsRepository,
    private val gson: Gson = Gson()
) {
    fun generateForSession(
        tradingDateIst: String,
        symbol: String = "NIFTYBEES",
        sessionCandles: List<Candle>,
        nowMs: Long = System.currentTimeMillis()
    ): EndOfDayReport {
        val dayBars = sessionCandles.filter { NseSessionCalendar.tradingDateIst(it.openTimeMs) == tradingDateIst }
        val barsToAnalyze = dayBars.ifEmpty { sessionCandles.takeLast(25) }

        val sessionOpen = barsToAnalyze.firstOrNull()?.open ?: 0.0
        val sessionClose = barsToAnalyze.lastOrNull()?.close ?: 0.0
        val sessionHigh = barsToAnalyze.maxOfOrNull { it.high } ?: 0.0
        val sessionLow = barsToAnalyze.minOfOrNull { it.low } ?: 0.0
        val pctChange = if (sessionOpen > 0.0) ((sessionClose - sessionOpen) / sessionOpen) * 100.0 else 0.0
        val snap = QuantIndicatorEngine.analyze(sessionCandles)

        val behaviour = if (barsToAnalyze.isNotEmpty()) {
            "$symbol ($tradingDateIst) opened ₹${f2(sessionOpen)}, high ₹${f2(sessionHigh)}, low ₹${f2(sessionLow)}, " +
                "closed ₹${f2(sessionClose)} (${String.format("%+.2f", pctChange)}%). Dominant closing regime: ${snap?.regime ?: "UNCERTAIN"}."
        } else {
            "No completed session candles recorded for $tradingDateIst."
        }

        val dayJournal: List<JournalEntry> = repository.getJournalEntriesByDate(tradingDateIst)
        val closedTrades = dayJournal.filter { it.eventOutcome == "SIMULATED_TRADE_CLOSED" }
        val riskRejects = dayJournal.filter { it.eventOutcome == "SIGNAL_REJECTED_RISK" }
        val falseSignals = closedTrades.filter { it.netPnlInr < 0.0 }

        val grossPnl = closedTrades.sumOf { it.grossPnlInr }
        val netPnl = closedTrades.sumOf { it.netPnlInr }

        val strategyBreakdown = closedTrades.groupBy { it.strategyId }.mapValues { (_, list) ->
            mapOf(
                "trades" to list.size,
                "wins" to list.count { it.netPnlInr > 0.0 },
                "gross_pnl_inr" to list.sumOf { it.grossPnlInr },
                "net_pnl_inr" to list.sumOf { it.netPnlInr }
            )
        }

        // Identify missed hypothetical intraday swings (>= 0.65% bar-to-bar swing without active entry)
        val missed = mutableListOf<String>()
        if (barsToAnalyze.size >= 4) {
            val swingMovePct = if (sessionLow > 0.0) ((sessionHigh - sessionLow) / sessionLow) * 100.0 else 0.0
            if (swingMovePct >= 0.70 && closedTrades.isEmpty()) {
                missed.add("Intraday range expanded ${f2(swingMovePct)}% (₹${f2(sessionLow)} -> ₹${f2(sessionHigh)}) with 0 executed paper trades; review entry filter strictness in Historical Replay.")
            }
        }

        val falseSignalNotes = falseSignals.map {
            "${it.strategyId} @ ₹${f2(it.entryPrice ?: 0.0)} -> ₹${f2(it.exitPrice ?: 0.0)} (Net ₹${f2(it.netPnlInr)}): ${it.lessonsNotes}"
        }

        val riskEffectiveness = mapOf(
            "rejected_signals_count" to riskRejects.size,
            "rejection_reasons" to riskRejects.map { it.lessonsNotes }.take(5),
            "daily_loss_cap_breached" to (netPnl <= -2_500.0)
        )

        val aiAssistedTrades = closedTrades.filter { it.aiAssisted }
        val aiAccuracy = if (aiAssistedTrades.isNotEmpty()) {
            (aiAssistedTrades.count { it.netPnlInr > 0.0 }.toDouble() / aiAssistedTrades.size.toDouble()) * 100.0
        } else {
            null
        }

        val budget = repository.getBudgetStatus(nowMs)
        val errors = repository.getRecentActivity(100)
            .filter { it.severity in listOf("WARNING", "CRITICAL") && NseSessionCalendar.tradingDateIst(it.createdAtMs) == tradingDateIst }
            .map { "${it.category}: ${it.headline}" }
            .take(10)

        // Proposed backtest hypotheses ONLY (Section 20: NEVER auto-deployed!)
        val hypotheses = mutableListOf<String>()
        if (falseSignals.size >= 2) {
            hypotheses.add("HYPOTHESIS (Backtest Only - Not Auto-Deployed): Test increasing min_rvol from 1.25 to 1.40 on Breakout Simulation to filter choppy intraday fades.")
        }
        if (abs(grossPnl - netPnl) > 40.0 && closedTrades.size >= 3) {
            hypotheses.add("HYPOTHESIS (Backtest Only - Not Auto-Deployed): Statutory + brokerage drag was ₹${f2(grossPnl - netPnl)}; evaluate widening target ATR multiplier by +0.2x in Walk-Forward mode.")
        }
        if (hypotheses.isEmpty()) {
            hypotheses.add("Maintain current human-approved v1 strategy parameters; accumulate >=30 out-of-sample trades before parameter revision.")
        }

        val report = EndOfDayReport(
            reportId = "EOD-$symbol-$tradingDateIst",
            tradingDateIst = tradingDateIst,
            symbol = symbol,
            marketBehaviourSummary = behaviour,
            totalSimulatedTrades = closedTrades.size,
            grossPnlInr = grossPnl,
            netPnlInr = netPnl,
            strategyBreakdownJson = gson.toJson(strategyBreakdown),
            missedOpportunitiesJson = gson.toJson(missed),
            falseSignalsJson = gson.toJson(falseSignalNotes),
            riskEffectivenessJson = gson.toJson(riskEffectiveness),
            aiAccuracyScore = aiAccuracy,
            apiSpendUsd = budget.dailySpentUsd,
            technicalFailuresJson = gson.toJson(errors),
            proposedBacktestHypothesesJson = gson.toJson(hypotheses),
            createdAtMs = nowMs
        )
        repository.saveEndOfDayReport(report)
        return report
    }

    private fun f2(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
}
