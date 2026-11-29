package com.tradeos.ai.domain.analytics

import com.tradeos.ai.core.model.JournalEntry
import com.tradeos.ai.core.model.PerformanceAnalyticsSummary
import com.tradeos.ai.core.model.StrategyStats
import kotlin.math.abs
import kotlin.math.max

/**
 * Dedicated Quantitative Performance Analytics Engine (Section 16).
 * - Distinguishes Gross returns from Net returns after estimated NSE brokerage & statutory fees.
 * - Compares AI-assisted vs Rules-only strategy performance.
 * - Enforces statistical honesty: flags sample sizes < 30 closed simulated trades so a strategy is
 *   NEVER falsely claimed to be profitable on insufficient evidence.
 */
object PerformanceAnalyticsEngine {

    const val MIN_STATISTICALLY_MEANINGFUL_TRADES = 30

    fun compute(
        journalEntries: List<JournalEntry>,
        initialCapitalInr: Double = 100_000.0,
        totalApiSpendUsd: Double = 0.0
    ): PerformanceAnalyticsSummary {
        val closedTrades = journalEntries
            .filter { it.eventOutcome == "SIMULATED_TRADE_CLOSED" }
            .sortedBy { it.exitTimeMs ?: it.createdAtMs }

        val riskViolationsCount = journalEntries.count { it.eventOutcome == "SIGNAL_REJECTED_RISK" }

        if (closedTrades.isEmpty()) {
            return PerformanceAnalyticsSummary(
                totalSimulatedTrades = 0,
                winningTrades = 0,
                losingTrades = 0,
                winRatePct = 0.0,
                averageWinNetInr = 0.0,
                averageLossNetInr = 0.0,
                expectancyNetInr = 0.0,
                profitFactorNet = 0.0,
                totalGrossPnlInr = 0.0,
                totalEstimatedFeesInr = 0.0,
                totalNetPnlInr = 0.0,
                maxDrawdownInr = 0.0,
                maxDrawdownPct = 0.0,
                equityCurve = listOf(System.currentTimeMillis() to initialCapitalInr),
                strategyPerformance = emptyMap(),
                hourOfDayNetPnl = emptyMap(),
                maxConsecutiveLosses = 0,
                riskRuleViolationsCount = riskViolationsCount,
                totalApiCostUsd = totalApiSpendUsd,
                aiAssistedWinRatePct = 0.0,
                rulesOnlyWinRatePct = 0.0,
                aiAssistedNetPnlInr = 0.0,
                rulesOnlyNetPnlInr = 0.0,
                statisticallySufficientSample = false,
                sampleWarning = "INSUFFICIENT DATA (0/$MIN_STATISTICALLY_MEANINGFUL_TRADES trades): Do not infer strategy profitability yet."
            )
        }

        val wins = closedTrades.filter { it.netPnlInr > 0.0 }
        val losses = closedTrades.filter { it.netPnlInr <= 0.0 }

        val total = closedTrades.size
        val winRate = (wins.size.toDouble() / total.toDouble()) * 100.0
        val avgWin = if (wins.isNotEmpty()) wins.map { it.netPnlInr }.average() else 0.0
        val avgLoss = if (losses.isNotEmpty()) losses.map { it.netPnlInr }.average() else 0.0 // negative or zero

        val pWin = wins.size.toDouble() / total.toDouble()
        val pLoss = 1.0 - pWin
        val expectancy = (pWin * avgWin) + (pLoss * avgLoss)

        val grossWinsSum = wins.sumOf { it.netPnlInr }
        val grossLossAbs = abs(losses.sumOf { it.netPnlInr })
        val profitFactor = when {
            grossLossAbs > 0.0 -> grossWinsSum / grossLossAbs
            grossWinsSum > 0.0 -> 99.99
            else -> 0.0
        }

        val totalGross = closedTrades.sumOf { it.grossPnlInr }
        val totalFees = closedTrades.sumOf { it.estimatedFeesInr }
        val totalNet = closedTrades.sumOf { it.netPnlInr }

        // Equity curve & Max Drawdown
        val equityCurve = ArrayList<Pair<Long, Double>>(total + 1)
        var equity = initialCapitalInr
        var peakEquity = initialCapitalInr
        var maxDdInr = 0.0
        var maxDdPct = 0.0
        var curConsecLosses = 0
        var maxConsecLosses = 0

        val firstTs = (closedTrades.first().entryTimeMs - 60_000L).coerceAtLeast(0L)
        equityCurve.add(firstTs to initialCapitalInr)

        for (t in closedTrades) {
            equity += t.netPnlInr
            equityCurve.add((t.exitTimeMs ?: t.createdAtMs) to equity)
            if (equity > peakEquity) {
                peakEquity = equity
            }
            val dd = peakEquity - equity
            if (dd > maxDdInr) {
                maxDdInr = dd
            }
            val ddPct = if (peakEquity > 0.0) (dd / peakEquity) * 100.0 else 0.0
            maxDdPct = max(maxDdPct, ddPct)

            if (t.netPnlInr <= 0.0) {
                curConsecLosses++
                maxConsecLosses = max(maxConsecLosses, curConsecLosses)
            } else {
                curConsecLosses = 0
            }
        }

        // Strategy-level breakdown
        val stratStats = closedTrades.groupBy { it.strategyId }.mapValues { (sid, list) ->
            val w = list.count { it.netPnlInr > 0.0 }
            StrategyStats(
                strategyId = sid,
                trades = list.size,
                winRatePct = (w.toDouble() / list.size.toDouble()) * 100.0,
                grossPnlInr = list.sumOf { it.grossPnlInr },
                netPnlInr = list.sumOf { it.netPnlInr }
            )
        }

        // Time-of-day (IST hour) breakdown
        val hourMap = closedTrades.groupBy { it.hourIst }.mapValues { (_, list) ->
            list.sumOf { it.netPnlInr }
        }.toSortedMap()

        // AI-assisted vs Rules-only split
        val aiTrades = closedTrades.filter { it.aiAssisted }
        val rulesTrades = closedTrades.filter { !it.aiAssisted }

        val aiWinRate = if (aiTrades.isNotEmpty()) (aiTrades.count { it.netPnlInr > 0.0 }.toDouble() / aiTrades.size) * 100.0 else 0.0
        val rulesWinRate = if (rulesTrades.isNotEmpty()) (rulesTrades.count { it.netPnlInr > 0.0 }.toDouble() / rulesTrades.size) * 100.0 else 0.0

        val sufficient = total >= MIN_STATISTICALLY_MEANINGFUL_TRADES
        val warning = if (!sufficient) {
            "UNVERIFIED SAMPLE ($total/$MIN_STATISTICALLY_MEANINGFUL_TRADES trades): Sample size is below statistical significance threshold; do not assume live profitability."
        } else {
            null
        }

        return PerformanceAnalyticsSummary(
            totalSimulatedTrades = total,
            winningTrades = wins.size,
            losingTrades = losses.size,
            winRatePct = winRate,
            averageWinNetInr = avgWin,
            averageLossNetInr = avgLoss,
            expectancyNetInr = expectancy,
            profitFactorNet = profitFactor,
            totalGrossPnlInr = totalGross,
            totalEstimatedFeesInr = totalFees,
            totalNetPnlInr = totalNet,
            maxDrawdownInr = maxDdInr,
            maxDrawdownPct = maxDdPct,
            equityCurve = equityCurve,
            strategyPerformance = stratStats,
            hourOfDayNetPnl = hourMap,
            maxConsecutiveLosses = maxConsecLosses,
            riskRuleViolationsCount = riskViolationsCount,
            totalApiCostUsd = totalApiSpendUsd,
            aiAssistedWinRatePct = aiWinRate,
            rulesOnlyWinRatePct = rulesWinRate,
            aiAssistedNetPnlInr = aiTrades.sumOf { it.netPnlInr },
            rulesOnlyNetPnlInr = rulesTrades.sumOf { it.netPnlInr },
            statisticallySufficientSample = sufficient,
            sampleWarning = warning
        )
    }
}
