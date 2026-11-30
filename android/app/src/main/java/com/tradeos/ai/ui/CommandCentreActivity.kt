package com.tradeos.ai.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.tradeos.ai.TradeOsApplication
import com.tradeos.ai.core.device.DeviceCompatibilityInspector
import com.tradeos.ai.core.model.DataFeedMode
import com.tradeos.ai.core.model.Timeframe
import com.tradeos.ai.core.security.CredentialKeys
import com.tradeos.ai.core.time.NseSessionCalendar
import com.tradeos.ai.domain.ai.AnthropicIntelligenceEngine
import com.tradeos.ai.domain.analytics.PerformanceAnalyticsEngine
import com.tradeos.ai.domain.quant.CandleAggregator
import com.tradeos.ai.domain.quant.QuantIndicatorEngine
import com.tradeos.ai.domain.replay.HistoricalReplayEngine
import com.tradeos.ai.service.MarketMonitorForegroundService
import com.tradeos.ai.ui.chart.CandlestickChartView
import com.tradeos.ai.ui.chart.EquityCurveView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Landscape Tablet Financial-Terminal Command Centre (Sections 13–20).
 * Provides multi-pane institutional graphite workspaces:
 * 1. Command Centre (Chart, Telemetry, Indicators, AI Interpretation, Positions, Activity Monitor, Emergency Stop)
 * 2. Strategies & Risk (7 Configurable Versioned Strategies + Deterministic Risk Constraints + Order Approval Mode)
 * 3. Trading Journal (Executed & Rejected Paper Trades, Chart PNG Snapshot, CSV Export, Daily/Weekly Summary)
 * 4. Performance Analytics (Equity Curve, Gross vs Net P&L, Drawdown, Strategy/Hour Breakdown, Sample Sufficiency)
 * 5. Historical Replay & Backtest (Step/Play/Speed, Causal Zero-Leakage Replay, Walk-Forward & Pre-flight Cost)
 * 6. EOD Reports & Settings (End-of-Day Intelligence, Keystore API Keys, Dynamic Haiku Discovery, Tablet Diagnostics)
 */
class CommandCentreActivity : Activity() {

    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private enum class WorkspaceTab(val title: String) {
        COMMAND_CENTRE("1. COMMAND CENTRE"),
        STRATEGIES_RISK("2. STRATEGIES & RISK"),
        JOURNAL("3. JOURNAL & EXPORT"),
        ANALYTICS("4. ANALYTICS"),
        REPLAY_BACKTEST("5. REPLAY & BACKTEST"),
        EOD_SETTINGS("6. EOD & SETTINGS")
    }

    private val app: TradeOsApplication by lazy { application as TradeOsApplication }

    private var activeTab: WorkspaceTab = WorkspaceTab.COMMAND_CENTRE
    private var selectedTimeframe: Timeframe = Timeframe.M15
    private var kioskImmersiveActive: Boolean = false

    private var replaySession: HistoricalReplayEngine.PlaybackSession? = null
    private var replayAutoPlayJob: Job? = null
    private var uiRefreshJob: Job? = null

    // Top Ribbon Views
    private lateinit var tvMarketBadge: TextView
    private lateinit var tvTimestampIst: TextView
    private lateinit var tvConnBadge: TextView
    private lateinit var tvEngineStateBadge: TextView
    private lateinit var btnEmergencyStop: Button
    private lateinit var btnKioskMode: Button
    private lateinit var tabButtonMap: Map<WorkspaceTab, Button>
    private lateinit var workspaceContainer: FrameLayout

    // Command Centre Live Views
    private var chartView: CandlestickChartView? = null
    private var tvPortfolioSummary: TextView? = null
    private var tvIndicatorsSummary: TextView? = null
    private var tvAiSummary: TextView? = null
    private var tvSignalAndPositions: TextView? = null
    private var llPendingApprovals: LinearLayout? = null
    private var llActivityEvents: LinearLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        setContentView(buildRootTerminalLayout())
        renderActiveWorkspace()
        startPeriodicTelemetryRefresh()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun buildRootTerminalLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0E14"))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // 1. Top Institutional Telemetry & Emergency Stop Ribbon
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.parseColor("#111621"))
        }

        val titleBrand = TextView(this).apply {
            text = "TRADEOS AI  [SIMULATED PAPER OS]"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 14f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(0, 0, dp(12), 0)
        }
        tvMarketBadge = pillBadge("NSE: CHECKING", "#1E293B", "#E6EDF7")
        tvConnBadge = pillBadge("FEED: OFFLINE REPLAY", "#1E293B", "#F59E0B")
        tvEngineStateBadge = pillBadge("FSM: MONITORING", "#1E293B", "#10B981")
        tvTimestampIst = TextView(this).apply {
            text = NseSessionCalendar.formatIst(System.currentTimeMillis())
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), 0, dp(10), 0)
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        btnKioskMode = actionButton("KIOSK PIN", "#1E293B", "#E6EDF7") {
            toggleKioskFullscreen()
        }

        btnEmergencyStop = actionButton("EMERGENCY STOP", "#B91C1C", "#FFFFFF") {
            lifecycleScope.launch(Dispatchers.IO) {
                val cur = app.repository.getRuntimeState().emergencyStopActive
                app.coordinator.triggerEmergencyStop(!cur)
                withContext(Dispatchers.Main) {
                    refreshCommandCentreData()
                    Toast.makeText(
                        this@CommandCentreActivity,
                        if (!cur) "EMERGENCY STOP ENGAGED: All new paper trades halted." else "Emergency Stop released.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        topBar.addView(titleBrand)
        topBar.addView(tvMarketBadge)
        topBar.addView(spaceH(6))
        topBar.addView(tvConnBadge)
        topBar.addView(spaceH(6))
        topBar.addView(tvEngineStateBadge)
        topBar.addView(tvTimestampIst)
        topBar.addView(spacer)
        topBar.addView(btnKioskMode)
        topBar.addView(spaceH(8))
        topBar.addView(btnEmergencyStop)
        root.addView(topBar)

        // 2. Workspace Navigation Strip
        val navScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor("#0F141E"))
        }
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val tabMap = LinkedHashMap<WorkspaceTab, Button>()
        for (tab in WorkspaceTab.entries) {
            val btn = actionButton(tab.title, "#171E2C", "#94A3B8") {
                activeTab = tab
                updateTabHighlights()
                renderActiveWorkspace()
            }
            tabMap[tab] = btn
            navRow.addView(btn)
            navRow.addView(spaceH(6))
        }
        tabButtonMap = tabMap
        navScroll.addView(navRow)
        root.addView(navScroll)
        root.addView(dividerLine())

        // 3. Main Dynamic Workspace Frame
        workspaceContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(workspaceContainer)
        updateTabHighlights()
        return root
    }

    private fun updateTabHighlights() {
        for ((tab, btn) in tabButtonMap) {
            val selected = tab == activeTab
            btn.background = roundedBg(if (selected) "#0284C7" else "#171E2C", "#243046")
            btn.setTextColor(Color.parseColor(if (selected) "#FFFFFF" else "#94A3B8"))
        }
    }

    private fun renderActiveWorkspace() {
        workspaceContainer.removeAllViews()
        chartView = null
        when (activeTab) {
            WorkspaceTab.COMMAND_CENTRE -> {
                workspaceContainer.addView(buildCommandCentreWorkspace())
                refreshCommandCentreData()
            }
            WorkspaceTab.STRATEGIES_RISK -> workspaceContainer.addView(buildStrategiesAndRiskWorkspace())
            WorkspaceTab.JOURNAL -> workspaceContainer.addView(buildJournalWorkspace())
            WorkspaceTab.ANALYTICS -> workspaceContainer.addView(buildAnalyticsWorkspace())
            WorkspaceTab.REPLAY_BACKTEST -> workspaceContainer.addView(buildReplayWorkspace())
            WorkspaceTab.EOD_SETTINGS -> workspaceContainer.addView(buildEodAndSettingsWorkspace())
        }
    }

    // ========================================================================
    // WORKSPACE 1: TABLET COMMAND CENTRE (Landscape 3-Column Financial Terminal)
    // ========================================================================
    private fun buildCommandCentreWorkspace(): View {
        val isWideLandscape = resources.configuration.screenWidthDp >= 720
        val outer = LinearLayout(this).apply {
            orientation = if (isWideLandscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // Left/Centre Deck (54% width on landscape tablet): Timeframe bar + CandlestickChartView + Quant Metrics
        val leftCol = cardColumn(weight = if (isWideLandscape) 0.54f else 1f, fillHeight = isWideLandscape)

        val tfBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tfBar.addView(sectionHeader("NSE:NIFTYBEES CHART"))
        tfBar.addView(spaceH(8))
        for (tf in Timeframe.entries) {
            val active = tf == selectedTimeframe
            val b = actionButton(tf.code.uppercase(), if (active) "#0369A1" else "#1A2232", "#E6EDF7") {
                selectedTimeframe = tf
                renderActiveWorkspace()
            }
            tfBar.addView(b)
            tfBar.addView(spaceH(4))
        }
        val btnRunCycle = actionButton("RUN CYCLE", "#065F46", "#FFFFFF") {
            lifecycleScope.launch(Dispatchers.IO) {
                val bars = app.repository.loadCompletedCandles("NIFTYBEES", "NSE", Timeframe.M15, 250)
                app.coordinator.runAutonomousCycle(bars)
                withContext(Dispatchers.Main) { refreshCommandCentreData() }
            }
        }
        val btnFgSvc = actionButton(if (MarketMonitorForegroundService.isRunning) "STOP BG SVC" else "START BG SVC", "#1E293B", "#38BDF8") {
            if (MarketMonitorForegroundService.isRunning) {
                MarketMonitorForegroundService.stop(this)
            } else {
                MarketMonitorForegroundService.start(this)
            }
            renderActiveWorkspace()
        }
        tfBar.addView(spaceH(6))
        tfBar.addView(btnRunCycle)
        tfBar.addView(spaceH(4))
        tfBar.addView(btnFgSvc)
        leftCol.addView(tfBar)
        leftCol.addView(spaceV(6))

        val cView = CandlestickChartView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (isWideLandscape) 0 else dp(300),
                if (isWideLandscape) 1f else 0f
            )
        }
        chartView = cView
        leftCol.addView(cView)
        leftCol.addView(spaceV(6))

        tvIndicatorsSummary = monoBlock("Calculating local quantitative indicators...")
        leftCol.addView(tvIndicatorsSummary)

        // Middle Deck (25% width): Portfolio, AI Interpretation, Signal, Open Positions, Human Approval Queue
        val midScroll = ScrollView(this).apply {
            layoutParams = if (isWideLandscape) {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.25f).apply { leftMargin = dp(8) }
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            }
            background = roundedBg("#111621", "#232E42")
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val midInner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        midInner.addView(sectionHeader("PORTFOLIO & RISK (SIMULATED)"))
        tvPortfolioSummary = monoBlock("Loading virtual portfolio...")
        midInner.addView(tvPortfolioSummary)
        midInner.addView(spaceV(8))

        val aiHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        aiHeaderRow.addView(sectionHeader("CLAUDE AI INTERPRETATION"))
        aiHeaderRow.addView(spaceH(6))
        aiHeaderRow.addView(actionButton("ASK CLAUDE", "#3730A3", "#FFFFFF") {
            lifecycleScope.launch(Dispatchers.IO) {
                val bars = app.repository.loadCompletedCandles("NIFTYBEES", "NSE", Timeframe.M15, 250)
                app.coordinator.runAutonomousCycle(bars, manualAiRequest = true)
                withContext(Dispatchers.Main) { refreshCommandCentreData() }
            }
        })
        midInner.addView(aiHeaderRow)
        tvAiSummary = monoBlock("Event-driven Claude Haiku standby ($5.00 USD budget protected).")
        midInner.addView(tvAiSummary)
        midInner.addView(spaceV(8))

        midInner.addView(sectionHeader("SIGNAL & SIMULATED POSITIONS"))
        tvSignalAndPositions = monoBlock("No open simulated positions.")
        midInner.addView(tvSignalAndPositions)
        llPendingApprovals = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        midInner.addView(llPendingApprovals)
        midScroll.addView(midInner)

        // Right Deck (21% width): Chronological AI & Engine Activity Monitor (tap row to inspect evidence!)
        val rightScroll = ScrollView(this).apply {
            layoutParams = if (isWideLandscape) {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.21f).apply { leftMargin = dp(8) }
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240)).apply { topMargin = dp(8) }
            }
            background = roundedBg("#111621", "#232E42")
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val rightInner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rightInner.addView(sectionHeader("AI ACTIVITY MONITOR (TAP FOR EVIDENCE)"))
        llActivityEvents = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rightInner.addView(llActivityEvents)
        rightScroll.addView(rightInner)

        if (isWideLandscape) {
            outer.addView(leftCol)
            outer.addView(midScroll)
            outer.addView(rightScroll)
        } else {
            val portraitScroll = ScrollView(this)
            val stack = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            stack.addView(leftCol)
            stack.addView(midScroll)
            stack.addView(rightScroll)
            portraitScroll.addView(stack)
            outer.addView(portraitScroll)
        }
        return outer
    }

    private fun refreshCommandCentreData() {
        lifecycleScope.launch(Dispatchers.IO) {
            val nowMs = System.currentTimeMillis()
            val runtime = app.repository.getRuntimeState()
            val base15m = app.repository.loadCompletedCandles("NIFTYBEES", "NSE", Timeframe.M15, 300)
            val displayCandles = if (selectedTimeframe == Timeframe.M15 || selectedTimeframe == Timeframe.M5) {
                base15m
            } else {
                CandleAggregator.resampleCompleted(base15m, selectedTimeframe, Long.MAX_VALUE).ifEmpty { base15m }
            }
            val snap = QuantIndicatorEngine.analyze(displayCandles)
            val openPositions = app.repository.getOpenPositions()
            val pendingOrders = app.repository.getPendingApprovalOrders()
            val budget = app.repository.getBudgetStatus(nowMs)
            val todayIst = NseSessionCalendar.tradingDateIst(nowMs)
            val (todayCount, _) = app.repository.getTodayTradesCountAndNetLoss(todayIst)
            val todayNetRealised = app.repository.getJournalEntriesByDate(todayIst)
                .filter { it.eventOutcome == "SIMULATED_TRADE_CLOSED" }
                .sumOf { it.netPnlInr }
            val unrealisedSum = openPositions.sumOf { it.unrealisedPnlInr }
            val marketValueOpen = openPositions.sumOf { it.currentLtp * it.quantity }
            val totalEquity = runtime.virtualCashInr + marketValueOpen
            val events = app.repository.getRecentActivity(35)
            val aiInterp = app.coordinator.latestAiInterpretation.value
            val sig = app.coordinator.latestCandidateSignal.value
            val sessionState = NseSessionCalendar.getSessionState(nowMs)
            val connHealth = app.zerodhaAdapter.connectionHealth.value

            withContext(Dispatchers.Main) {
                tvMarketBadge.text = "NSE: ${sessionState.name}"
                tvConnBadge.text = "${runtime.dataFeedMode.label} ($connHealth)"
                tvEngineStateBadge.text = if (runtime.emergencyStopActive) "KILL SWITCH ACTIVE" else "FSM: ${runtime.lifecycleState.name}"
                tvTimestampIst.text = NseSessionCalendar.formatIst(displayCandles.lastOrNull()?.closeTimeMs ?: nowMs)
                btnEmergencyStop.text = if (runtime.emergencyStopActive) "RELEASE STOP" else "EMERGENCY STOP"

                chartView?.bindData(
                    candles = displayCandles,
                    snapshot = snap,
                    activeSignal = sig,
                    openPosition = openPositions.firstOrNull(),
                    dataBanner = runtime.dataFeedMode.label
                )

                tvIndicatorsSummary?.text = if (snap != null) {
                    String.format(
                        "Dir: %-7s | Regime: %-15s | Vol: %-7s | ADX: %.1f | MTF Aligned: %s\n" +
                            "LTP: ₹%.2f | VWAP: ₹%s | EMA9/20/50/200: %s / %s / %s / %s | RSI14: %s | MACD-H: %s | ATR14: %s | RVOL: %sx",
                        snap.direction.name,
                        snap.regime.name,
                        snap.volatilityClassification,
                        snap.trendStrengthScore,
                        snap.multiTimeframe?.confirmed ?: false,
                        snap.closePrice,
                        f2n(snap.vwap),
                        f2n(snap.ema9),
                        f2n(snap.ema20),
                        f2n(snap.ema50),
                        f2n(snap.ema200),
                        f1n(snap.rsi14),
                        f2n(snap.macdHistogram),
                        f2n(snap.atr14),
                        f2n(snap.relativeVolume)
                    )
                } else {
                    "Insufficient candles for indicator computation."
                }

                tvPortfolioSummary?.text = String.format(
                    "Virtual Equity : ₹%,.2f (Cash ₹%,.2f)\n" +
                        "Daily Sim P&L  : ₹%+.2f Net | Unrealised: ₹%+.2f\n" +
                        "Trades Today   : %d / %d | Consec Losses: %d\n" +
                        "Risk Gate      : %s | Autonomous: %s\n" +
                        "AI API Budget  : $%.4f / $%.2f USD (%s)",
                    totalEquity,
                    runtime.virtualCashInr,
                    todayNetRealised,
                    unrealisedSum,
                    todayCount,
                    app.riskEngine.constraints.maxDailyTrades,
                    runtime.consecutiveLosses,
                    if (runtime.emergencyStopActive) "HALTED (EMERGENCY STOP)" else "ARMED & ENFORCING",
                    if (runtime.autonomousEnabled) "ON" else "PAUSED",
                    budget.totalSpentUsd,
                    budget.totalBudgetUsd,
                    if (budget.isSuspended) "SUSPENDED" else "OK"
                )

                tvAiSummary?.text = if (aiInterp != null) {
                    "Model: ${aiInterp.modelUsed} | Action: ${aiInterp.classification} (${aiInterp.marketRegime})\n" +
                        "Entry: ₹${f2n(aiInterp.entryZoneLow)}-₹${f2n(aiInterp.entryZoneHigh)} | SL: ₹${f2n(aiInterp.illustrativeStopLoss)} | TP: ₹${f2n(aiInterp.illustrativeTarget)}\n" +
                        "Confidence: ${f2n(aiInterp.rawConfidenceEstimate)} (${if (aiInterp.confidenceCalibrated) "CALIBRATED" else "UNCALIBRATED"})\n" +
                        "Summary: ${aiInterp.conciseExplanation}\n" +
                        "Invalidation: ${aiInterp.invalidationConditions.joinToString("; ")}"
                } else {
                    "Standby (Event-driven). Local quantitative & paper simulation operate autonomously with $0 token burn until a setup or manual request triggers Claude."
                }

                val posText = buildString {
                    if (sig != null) {
                        appendLine("Latest Candidate: [SIMULATED ${sig.action}] ${sig.strategyId.displayName}")
                        appendLine("Entry ₹${f2(sig.referenceEntryPrice)} | SL ₹${f2(sig.stopLossPrice)} | TP ₹${f2(sig.targetPrice)} (R:R ${f1(sig.riskRewardRatio)})")
                        appendLine("Why: ${sig.rationale}\n")
                    }
                    if (openPositions.isEmpty()) {
                        append("Open Simulated Positions: NONE")
                    } else {
                        for (p in openPositions) {
                            appendLine("[SIMULATED ${p.side}] ${p.quantity} ${p.symbol} @ ₹${f2(p.entryPrice)}")
                            append("LTP ₹${f2(p.currentLtp)} | Unrealised ₹${String.format("%+.2f", p.unrealisedPnlInr)} | SL ₹${f2(p.stopLossPrice)} | TP ₹${f2(p.targetPrice)}")
                        }
                    }
                }
                tvSignalAndPositions?.text = posText

                llPendingApprovals?.let { box ->
                    box.removeAllViews()
                    for (ord in pendingOrders) {
                        box.addView(spaceV(6))
                        box.addView(monoBlock("PENDING HUMAN REVIEW: ${ord.orderId}\n[SIMULATED ${ord.side}] ${ord.requestedQty} ${ord.symbol} @ ₹${f2(ord.requestedPrice)}"))
                        val row = LinearLayout(this@CommandCentreActivity).apply { orientation = LinearLayout.HORIZONTAL }
                        row.addView(actionButton("APPROVE SIM", "#059669", "#FFFFFF") {
                            lifecycleScope.launch(Dispatchers.IO) {
                                app.coordinator.reviewStagedOrder(ord.orderId, approve = true)
                                withContext(Dispatchers.Main) { refreshCommandCentreData() }
                            }
                        })
                        row.addView(spaceH(6))
                        row.addView(actionButton("REJECT", "#DC2626", "#FFFFFF") {
                            lifecycleScope.launch(Dispatchers.IO) {
                                app.coordinator.reviewStagedOrder(ord.orderId, approve = false)
                                withContext(Dispatchers.Main) { refreshCommandCentreData() }
                            }
                        })
                        box.addView(row)
                    }
                }

                llActivityEvents?.let { list ->
                    list.removeAllViews()
                    for (ev in events) {
                        val color = when (ev.severity) {
                            "SUCCESS" -> "#10B981"
                            "WARNING" -> "#F59E0B"
                            "CRITICAL" -> "#EF4444"
                            else -> "#CBD5E1"
                        }
                        val item = TextView(this@CommandCentreActivity).apply {
                            val timeShort = NseSessionCalendar.formatIst(ev.createdAtMs).substringAfter(" ")
                            text = "[$timeShort] ${ev.category}: ${ev.headline}"
                            setTextColor(Color.parseColor(color))
                            textSize = 11f
                            typeface = Typeface.MONOSPACE
                            setPadding(dp(6), dp(5), dp(6), dp(5))
                            background = roundedBg("#171E2C", "#232E42")
                            setOnClickListener {
                                AlertDialog.Builder(this@CommandCentreActivity)
                                    .setTitle("${ev.category} — Decision Evidence")
                                    .setMessage("Headline:\n${ev.headline}\n\nTimestamp:\n${NseSessionCalendar.formatIst(ev.createdAtMs)}\n\nRaw Evidence JSON:\n${ev.evidenceJson}")
                                    .setPositiveButton("Close", null)
                                    .show()
                            }
                        }
                        list.addView(item)
                        list.addView(spaceV(4))
                    }
                }
            }
        }
    }

    // ========================================================================
    // WORKSPACE 2: STRATEGIES & DETERMINISTIC RISK ENGINE
    // ========================================================================
    private fun buildStrategiesAndRiskWorkspace(): View {
        val scroll = ScrollView(this).apply { setPadding(dp(14), dp(14), dp(14), dp(14)) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val runtime = app.repository.getRuntimeState()
        val baseCandles = app.repository.loadCompletedCandles("NIFTYBEES", "NSE", Timeframe.M15, 250)
        val currentRegime = QuantIndicatorEngine.analyze(baseCandles)?.regime

        col.addView(sectionHeader("EXECUTION WORKFLOW & VIRTUAL CAPITAL"))
        val cbAuto = CheckBox(this).apply {
            text = "Enable Autonomous Paper Execution Loop"
            setTextColor(Color.parseColor("#E6EDF7"))
            isChecked = runtime.autonomousEnabled
            setOnCheckedChangeListener { _, checked -> app.repository.updateEngineFlags(autonomousEnabled = checked) }
        }
        val cbHumanReview = CheckBox(this).apply {
            text = "Require Human Order-Review Approval Before Simulated Fill (Practice Workflow)"
            setTextColor(Color.parseColor("#E6EDF7"))
            isChecked = runtime.requireHumanOrderApproval
            setOnCheckedChangeListener { _, checked -> app.repository.updateEngineFlags(requireHumanOrderApproval = checked) }
        }
        col.addView(cbAuto)
        col.addView(cbHumanReview)

        val capRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val etCapital = styledInput("Virtual Capital INR", String.format("%.0f", runtime.initialCapitalInr), numeric = true)
        capRow.addView(etCapital)
        capRow.addView(spaceH(8))
        capRow.addView(actionButton("RESET VIRTUAL BALANCE", "#0284C7", "#FFFFFF") {
            val v = etCapital.text.toString().toDoubleOrNull()
            if (v != null && v >= 1_000.0) {
                app.repository.updateEngineFlags(virtualCashInr = v, initialCapitalInr = v)
                Toast.makeText(this, "Virtual paper balance set to ₹${String.format("%,.2f", v)}", Toast.LENGTH_SHORT).show()
            }
        })
        col.addView(capRow)
        col.addView(spaceV(12))

        col.addView(sectionHeader("DETERMINISTIC RISK CONSTRAINTS (HIGHER AUTHORITY THAN AI)"))
        val rc = app.riskEngine.constraints
        val etMaxTradeLoss = styledInput("Max Loss/Trade (₹)", rc.maxLossPerTradeInr.toString(), numeric = true)
        val etMaxDailyLoss = styledInput("Max Daily Loss (₹)", rc.maxDailyLossInr.toString(), numeric = true)
        val etMinRr = styledInput("Min R:R Ratio", rc.minRiskRewardRatio.toString(), numeric = true)
        val etMaxTrades = styledInput("Max Daily Trades", rc.maxDailyTrades.toString(), numeric = true)
        val riskRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        riskRow.addView(etMaxTradeLoss)
        riskRow.addView(spaceH(6))
        riskRow.addView(etMaxDailyLoss)
        riskRow.addView(spaceH(6))
        riskRow.addView(etMinRr)
        riskRow.addView(spaceH(6))
        riskRow.addView(etMaxTrades)
        riskRow.addView(spaceH(8))
        riskRow.addView(actionButton("SAVE RISK RULES", "#059669", "#FFFFFF") {
            app.riskEngine.constraints = rc.copy(
                maxLossPerTradeInr = etMaxTradeLoss.text.toString().toDoubleOrNull() ?: rc.maxLossPerTradeInr,
                maxDailyLossInr = etMaxDailyLoss.text.toString().toDoubleOrNull() ?: rc.maxDailyLossInr,
                minRiskRewardRatio = etMinRr.text.toString().toDoubleOrNull() ?: rc.minRiskRewardRatio,
                maxDailyTrades = etMaxTrades.text.toString().toIntOrNull() ?: rc.maxDailyTrades
            )
            Toast.makeText(this, "Updated deterministic risk limits.", Toast.LENGTH_SHORT).show()
        })
        col.addView(riskRow)
        col.addView(spaceV(14))

        col.addView(sectionHeader("VERSIONED RESEARCH STRATEGIES (CURRENT REGIME: ${currentRegime ?: "UNCERTAIN"})"))
        for (cfg in app.strategyEngine.getActiveConfigs()) {
            val compat = currentRegime != null && currentRegime in cfg.compatibleRegimes
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg("#111621", "#232E42")
                setPadding(dp(10), dp(10), dp(10), dp(10))
            }
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val cb = CheckBox(this).apply {
                text = "${cfg.strategyId.displayName} (v${cfg.version}) — ${if (compat) "REGIME COMPATIBLE" else "INACTIVE IN $currentRegime"}"
                setTextColor(Color.parseColor(if (compat) "#10B981" else "#E6EDF7"))
                isChecked = cfg.enabled
                setOnCheckedChangeListener { _, en ->
                    app.strategyEngine.applyUserReviewedConfig(cfg.copy(enabled = en))
                }
            }
            top.addView(cb)
            card.addView(top)
            card.addView(monoBlock("Compatible Regimes: ${cfg.compatibleRegimes.joinToString()} | Params: ${cfg.parameters}\nAssumptions: ${cfg.assumptions}"))
            col.addView(card)
            col.addView(spaceV(8))
        }

        scroll.addView(col)
        return scroll
    }

    // ========================================================================
    // WORKSPACE 3: SIMULATED TRADING JOURNAL, SNAPSHOTS & CSV EXPORT
    // ========================================================================
    private fun buildJournalWorkspace(): View {
        val scroll = ScrollView(this).apply { setPadding(dp(14), dp(14), dp(14), dp(14)) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val entries = app.repository.getAllJournalEntries(200)
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(actionButton("EXPORT JOURNAL CSV", "#0284C7", "#FFFFFF") {
            val csv = app.repository.exportJournalToCsv(entries)
            val outDir = File(getExternalFilesDir(null) ?: filesDir, "exports").apply { mkdirs() }
            val file = File(outDir, "tradeos_simulated_journal_${System.currentTimeMillis()}.csv")
            file.writeText(csv, Charsets.UTF_8)
            Toast.makeText(this, "Exported CSV: ${file.absolutePath}", Toast.LENGTH_LONG).show()
        })
        btnRow.addView(spaceH(8))
        btnRow.addView(actionButton("CAPTURE CHART SNAPSHOT PNG", "#059669", "#FFFFFF") {
            val tempChart = CandlestickChartView(this).apply {
                val c = app.repository.loadCompletedCandles("NIFTYBEES", "NSE", Timeframe.M15, 100)
                bindData(c, QuantIndicatorEngine.analyze(c), null, null, app.repository.getRuntimeState().dataFeedMode.label)
                measure(View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
                layout(0, 0, 1280, 720)
            }
            val dir = File(getExternalFilesDir(null) ?: filesDir, "snapshots")
            val png = tempChart.exportSnapshotPng(dir)
            Toast.makeText(this, if (png != null) "Saved chart PNG: ${png.absolutePath}" else "Snapshot failed", Toast.LENGTH_LONG).show()
        })
        col.addView(sectionHeader("SIMULATED TRADING JOURNAL (${entries.size} RECORDED EVENTS)"))
        col.addView(btnRow)
        col.addView(spaceV(10))

        // Daily & Weekly Rollup Summary
        val closed = entries.filter { it.eventOutcome == "SIMULATED_TRADE_CLOSED" }
        val byDate = closed.groupBy { it.tradingDateIst }
        val rollupText = if (byDate.isEmpty()) {
            "Daily/Weekly Summary: 0 closed simulated trades recorded yet. Run Historical Replay or wait for autonomous session signals."
        } else {
            byDate.entries.take(7).joinToString("\n") { (d, list) ->
                "Date $d : ${list.size} sim trades | Gross ₹${f2(list.sumOf { it.grossPnlInr })} | Fees ₹${f2(list.sumOf { it.estimatedFeesInr })} | Net ₹${f2(list.sumOf { it.netPnlInr })}"
            }
        }
        col.addView(monoBlock(rollupText))
        col.addView(spaceV(10))

        for (e in entries.take(60)) {
            val text = "[SIMULATED] ${e.tradingDateIst} | ${e.eventOutcome} | ${e.symbol} (${e.strategyId})\n" +
                "Entry: ${e.entryPrice ?: "-"} | Exit: ${e.exitPrice ?: "-"} | Qty: ${e.quantity ?: 0} | SL: ${e.stopLossPrice ?: "-"} | TP: ${e.targetPrice ?: "-"}\n" +
                "Gross: ₹${f2(e.grossPnlInr)} | Fees: ₹${f2(e.estimatedFeesInr)} | Net: ₹${f2(e.netPnlInr)} | Regime: ${e.marketRegime}\n" +
                "Lessons: ${e.lessonsNotes}"
            col.addView(monoBlock(text))
            col.addView(spaceV(6))
        }

        scroll.addView(col)
        return scroll
    }

    // ========================================================================
    // WORKSPACE 4: PERFORMANCE ANALYTICS & EQUITY CURVE
    // ========================================================================
    private fun buildAnalyticsWorkspace(): View {
        val scroll = ScrollView(this).apply { setPadding(dp(14), dp(14), dp(14), dp(14)) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val runtime = app.repository.getRuntimeState()
        val budget = app.repository.getBudgetStatus()
        val summary = PerformanceAnalyticsEngine.compute(
            journalEntries = app.repository.getAllJournalEntries(1000),
            initialCapitalInr = runtime.initialCapitalInr,
            totalApiSpendUsd = budget.totalSpentUsd
        )

        col.addView(sectionHeader("QUANTITATIVE PERFORMANCE ANALYTICS (SIMULATED PAPER)"))
        summary.sampleWarning?.let { warn ->
            col.addView(pillBadge(warn, "#78350F", "#FDE68A"))
            col.addView(spaceV(8))
        }

        val eqView = EquityCurveView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200))
            setEquityCurve(summary.equityCurve, runtime.initialCapitalInr)
        }
        col.addView(eqView)
        col.addView(spaceV(10))

        val kpiText = String.format(
            "Total Simulated Trades : %d (Wins: %d | Losses: %d | Win Rate: %.1f%%)\n" +
                "Gross P&L              : ₹%+.2f\n" +
                "Estimated NSE Fees     : ₹%.2f\n" +
                "Net P&L (After Costs)  : ₹%+.2f\n" +
                "Avg Win / Avg Loss Net : ₹%+.2f / ₹%+.2f\n" +
                "Expectancy / Trade     : ₹%+.2f | Profit Factor: %.2f\n" +
                "Max Drawdown           : ₹%.2f (%.2f%%) | Max Consecutive Losses: %d\n" +
                "Risk Rule Rejections   : %d | Cumulative Claude API Cost: $%.4f USD\n" +
                "AI-Assisted vs Rules   : AI Net ₹%+.2f (%.1f%% WR)  vs  Rules-Only Net ₹%+.2f (%.1f%% WR)",
            summary.totalSimulatedTrades,
            summary.winningTrades,
            summary.losingTrades,
            summary.winRatePct,
            summary.totalGrossPnlInr,
            summary.totalEstimatedFeesInr,
            summary.totalNetPnlInr,
            summary.averageWinNetInr,
            summary.averageLossNetInr,
            summary.expectancyNetInr,
            summary.profitFactorNet,
            summary.maxDrawdownInr,
            summary.maxDrawdownPct,
            summary.maxConsecutiveLosses,
            summary.riskRuleViolationsCount,
            summary.totalApiCostUsd,
            summary.aiAssistedNetPnlInr,
            summary.aiAssistedWinRatePct,
            summary.rulesOnlyNetPnlInr,
            summary.rulesOnlyWinRatePct
        )
        col.addView(monoBlock(kpiText))
        col.addView(spaceV(10))

        val stratLines = if (summary.strategyPerformance.isEmpty()) {
            "Strategy Breakdown: No closed trades yet."
        } else {
            summary.strategyPerformance.values.joinToString("\n") {
                String.format("%-24s : %2d trades | WR %5.1f%% | Gross ₹%+.2f | Net ₹%+.2f", it.strategyId, it.trades, it.winRatePct, it.grossPnlInr, it.netPnlInr)
            }
        }
        col.addView(sectionHeader("STRATEGY & IST TIME-OF-DAY ATTRIBUTION"))
        val hourLines = summary.hourOfDayNetPnl.entries.joinToString(" | ") { "${it.key}:00 IST -> ₹${f2(it.value)}" }
        col.addView(monoBlock("$stratLines\n\nIST Hour Attribution: ${hourLines.ifEmpty { "N/A" }}"))

        scroll.addView(col)
        return scroll
    }

    // ========================================================================
    // WORKSPACE 5: HISTORICAL REPLAY & WALK-FORWARD BACKTESTING
    // ========================================================================
    private fun buildReplayWorkspace(): View {
        val scroll = ScrollView(this).apply { setPadding(dp(14), dp(14), dp(14), dp(14)) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val allCandles = app.repository.loadCompletedCandles("NIFTYBEES", "NSE", Timeframe.M15, 500)
        if (replaySession == null) {
            replaySession = HistoricalReplayEngine.PlaybackSession(allCandles)
        }
        val session = replaySession!!
        val estAiCost = app.replayEngine.estimateAiAssistedReplayCostUsd(allCandles.size)

        col.addView(sectionHeader("DETERMINISTIC HISTORICAL REPLAY (ZERO FUTURE LOOK-AHEAD)"))
        col.addView(
            monoBlock(
                "Dataset: ${allCandles.size} NSE:NIFTYBEES 15m candles (Strictly HISTORICAL_REPLAY)\n" +
                    "Default Backtest Mode: Local Rules-Only ($0.00 Claude API Cost)\n" +
                    "Optional AI-Assisted Replay Pre-Flight Cost Estimate: $${String.format("%.4f", estAiCost)} USD"
            )
        )
        col.addView(spaceV(8))

        val replayChart = CandlestickChartView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260))
        }
        val tvReplayStatus = monoBlock("")

        fun refreshReplayView() {
            val vis = session.visibleCandles()
            val snap = QuantIndicatorEngine.analyze(vis)
            replayChart.bindData(vis, snap, null, session.openPositions.firstOrNull(), "DETERMINISTIC REPLAY (${session.currentIndex + 1}/${session.totalBars()})")
            val perf = PerformanceAnalyticsEngine.compute(session.journal, session.config.initialCapitalInr)
            tvReplayStatus.text = String.format(
                "Cursor: Bar %d / %d | Speed: %dx | Virtual Cash: ₹%,.2f | Closed Replay Trades: %d | Net P&L: ₹%+.2f | Max DD: ₹%.2f",
                session.currentIndex + 1,
                session.totalBars(),
                session.speedMultiplier,
                session.virtualCashInr,
                perf.totalSimulatedTrades,
                perf.totalNetPnlInr,
                perf.maxDrawdownInr
            )
        }

        val ctrlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ctrlRow.addView(actionButton("STEP +1 CANDLE", "#0284C7", "#FFFFFF") {
            session.stepForwardOneCandle()
            refreshReplayView()
        })
        ctrlRow.addView(spaceH(6))
        ctrlRow.addView(actionButton("PLAY / PAUSE", "#059669", "#FFFFFF") {
            session.isPaused = !session.isPaused
            replayAutoPlayJob?.cancel()
            if (!session.isPaused) {
                replayAutoPlayJob = lifecycleScope.launch {
                    while (isActive && !session.isPaused && session.hasNext()) {
                        session.stepForwardOneCandle()
                        refreshReplayView()
                        delay((600L / session.speedMultiplier).coerceAtLeast(30L))
                    }
                }
            }
        })
        ctrlRow.addView(spaceH(6))
        for (spd in listOf(1, 5, 20)) {
            ctrlRow.addView(actionButton("${spd}x", "#1E293B", "#38BDF8") {
                session.speedMultiplier = spd
                refreshReplayView()
            })
            ctrlRow.addView(spaceH(4))
        }
        ctrlRow.addView(actionButton("RESET", "#475569", "#FFFFFF") {
            replayAutoPlayJob?.cancel()
            replaySession = HistoricalReplayEngine.PlaybackSession(allCandles)
            renderActiveWorkspace()
        })
        col.addView(ctrlRow)
        col.addView(spaceV(8))
        col.addView(replayChart)
        col.addView(spaceV(6))
        col.addView(tvReplayStatus)
        col.addView(spaceV(10))

        val tvWalkForward = monoBlock("Tap 'RUN WALK-FORWARD & STRATEGY SUITE' to execute In-Sample (70%), Out-of-Sample (30%), 3-Window Walk-Forward, and all 7 isolated strategies.")
        col.addView(actionButton("RUN WALK-FORWARD & 7-STRATEGY COMPARISON ($0 API COST)", "#6D28D9", "#FFFFFF") {
            lifecycleScope.launch(Dispatchers.Default) {
                val wf = app.replayEngine.runWalkForwardAndComparison(allCandles)
                // Persist replay journal into main journal if user wants analytical inspection
                wf.inSampleResult.journalEntries.forEach { app.repository.insertJournalEntry(it) }
                wf.outOfSampleResult.journalEntries.forEach { app.repository.insertJournalEntry(it) }
                val reportText = buildString {
                    appendLine("=== IN-SAMPLE (70%) vs OUT-OF-SAMPLE (30%) ===")
                    appendLine("In-Sample     : ${wf.inSampleResult.summary.totalSimulatedTrades} trades | Net ₹${f2(wf.inSampleResult.summary.totalNetPnlInr)} | WR ${f1(wf.inSampleResult.summary.winRatePct)}% | DD ₹${f2(wf.inSampleResult.summary.maxDrawdownInr)}")
                    appendLine("Out-of-Sample : ${wf.outOfSampleResult.summary.totalSimulatedTrades} trades | Net ₹${f2(wf.outOfSampleResult.summary.totalNetPnlInr)} | WR ${f1(wf.outOfSampleResult.summary.winRatePct)}% | DD ₹${f2(wf.outOfSampleResult.summary.maxDrawdownInr)}")
                    appendLine("\n=== WALK-FORWARD WINDOWS ===")
                    wf.windowSummaries.forEachIndexed { i, s ->
                        appendLine("Window #${i + 1}: ${s.totalSimulatedTrades} trades | Net ₹${f2(s.totalNetPnlInr)} | PF ${f2(s.profitFactorNet)}")
                    }
                    appendLine("\n=== ISOLATED 7-STRATEGY LEADERBOARD ===")
                    wf.strategyLeaderboard.forEach { (sid, s) ->
                        appendLine(String.format("%-28s : %2d trades | Net ₹%+.2f | WR %.1f%%", sid.displayName, s.totalSimulatedTrades, s.totalNetPnlInr, s.winRatePct))
                    }
                }
                withContext(Dispatchers.Main) { tvWalkForward.text = reportText }
            }
        })
        col.addView(spaceV(6))
        col.addView(tvWalkForward)

        refreshReplayView()
        scroll.addView(col)
        return scroll
    }

    // ========================================================================
    // WORKSPACE 6: END-OF-DAY REPORTS, SECURE KEYSTORE SETTINGS & DIAGNOSTICS
    // ========================================================================
    private fun buildEodAndSettingsWorkspace(): View {
        val scroll = ScrollView(this).apply { setPadding(dp(14), dp(14), dp(14), dp(14)) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // 1. Secure Credentials & Anthropic Budget Setup
        col.addView(sectionHeader("SECURE CREDENTIAL VAULT (ANDROID KEYSTORE AES-256-GCM)"))
        val etBackendUrl = styledInput("Protected Backend URL (Optional, e.g. https://...)", app.credentialVault.getSecret(CredentialKeys.BACKEND_BASE_URL).orEmpty())
        val etBackendToken = styledInput("Backend Bearer Token", "", password = true)
        val etAnthropicKey = styledInput("Anthropic API Key (sk-ant-...)", "", password = true)
        val etModelId = styledInput("Claude Model ID (auto-discovers Haiku if blank)", app.credentialVault.getSecret(CredentialKeys.ANTHROPIC_MODEL_ID).orEmpty())
        val etTotalBudget = styledInput("Total AI Budget USD", app.repository.getDoubleConfig("ai_total_budget_usd", 5.0).toString(), numeric = true)
        val etDailyBudget = styledInput("Daily AI Budget USD", app.repository.getDoubleConfig("ai_daily_budget_usd", 1.0).toString(), numeric = true)
        val etZerodhaKey = styledInput("Zerodha Kite API Key", app.credentialVault.getSecret(CredentialKeys.ZERODHA_API_KEY).orEmpty())
        val etZerodhaToken = styledInput("Zerodha Access Token", "", password = true)

        col.addView(etBackendUrl)
        col.addView(spaceV(4))
        col.addView(etBackendToken)
        col.addView(spaceV(4))
        col.addView(etAnthropicKey)
        col.addView(spaceV(4))
        col.addView(etModelId)
        col.addView(spaceV(4))

        val budgetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        budgetRow.addView(etTotalBudget)
        budgetRow.addView(spaceH(8))
        budgetRow.addView(etDailyBudget)
        col.addView(budgetRow)
        col.addView(spaceV(4))
        col.addView(etZerodhaKey)
        col.addView(spaceV(4))
        col.addView(etZerodhaToken)
        col.addView(spaceV(8))

        val tvConnResult = monoBlock(
            "Stored Keys Status: Anthropic=${CredentialKeys.redact(app.credentialVault.getSecret(CredentialKeys.ANTHROPIC_API_KEY))} | " +
                "Model=${app.credentialVault.getSecret(CredentialKeys.ANTHROPIC_MODEL_ID) ?: "<AUTO_HAIKU>"} | " +
                "Zerodha=${CredentialKeys.redact(app.credentialVault.getSecret(CredentialKeys.ZERODHA_ACCESS_TOKEN))}"
        )

        val secRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        secRow.addView(actionButton("SAVE TO KEYSTORE", "#059669", "#FFFFFF") {
            if (etBackendUrl.text.isNotBlank()) app.credentialVault.putSecret(CredentialKeys.BACKEND_BASE_URL, etBackendUrl.text.toString())
            if (etBackendToken.text.isNotBlank()) app.credentialVault.putSecret(CredentialKeys.BACKEND_BEARER_TOKEN, etBackendToken.text.toString())
            if (etAnthropicKey.text.isNotBlank()) app.credentialVault.putSecret(CredentialKeys.ANTHROPIC_API_KEY, etAnthropicKey.text.toString())
            if (etModelId.text.isNotBlank()) app.credentialVault.putSecret(CredentialKeys.ANTHROPIC_MODEL_ID, etModelId.text.toString())
            if (etZerodhaKey.text.isNotBlank()) app.credentialVault.putSecret(CredentialKeys.ZERODHA_API_KEY, etZerodhaKey.text.toString())
            if (etZerodhaToken.text.isNotBlank()) app.credentialVault.putSecret(CredentialKeys.ZERODHA_ACCESS_TOKEN, etZerodhaToken.text.toString())

            etTotalBudget.text.toString().toDoubleOrNull()?.let { app.repository.putConfig("ai_total_budget_usd", it.toString()) }
            etDailyBudget.text.toString().toDoubleOrNull()?.let { app.repository.putConfig("ai_daily_budget_usd", it.toString()) }

            app.zerodhaAdapter.configureCredentials(
                app.credentialVault.getSecret(CredentialKeys.ZERODHA_API_KEY).orEmpty(),
                app.credentialVault.getSecret(CredentialKeys.ZERODHA_ACCESS_TOKEN).orEmpty()
            )
            app.repository.updateEngineFlags(
                dataFeedMode = if (app.zerodhaAdapter.hasCredentials()) DataFeedMode.ZERODHA_LIVE else DataFeedMode.HISTORICAL_REPLAY
            )
            Toast.makeText(this, "Encrypted credentials saved in Android Keystore.", Toast.LENGTH_SHORT).show()
            renderActiveWorkspace()
        })
        secRow.addView(spaceH(6))
        secRow.addView(actionButton("TEST CLAUDE & DISCOVER HAIKU", "#0284C7", "#FFFFFF") {
            lifecycleScope.launch(Dispatchers.IO) {
                val res = app.aiEngine.discoverSupportedModels()
                val msg = when (res) {
                    is AnthropicIntelligenceEngine.AiResult.Success -> {
                        "Verified ${res.data.size} Anthropic models:\n" +
                            res.data.joinToString("\n") { "• ${it.id} (${it.displayName}) ${if (it.isHaikuCostEfficient) "[COST-EFFICIENT HAIKU]" else ""}" }
                    }
                    is AnthropicIntelligenceEngine.AiResult.MissingCredentials -> res.reason
                    is AnthropicIntelligenceEngine.AiResult.ApiError -> res.message
                    else -> "Unable to query models."
                }
                withContext(Dispatchers.Main) { tvConnResult.text = msg }
            }
        })
        secRow.addView(spaceH(6))
        secRow.addView(actionButton("ZERODHA OAUTH LOGIN", "#D97706", "#FFFFFF") {
            val zKey = app.credentialVault.getSecret(CredentialKeys.ZERODHA_API_KEY).orEmpty()
            if (zKey.isBlank()) {
                Toast.makeText(this, "Save your Zerodha API Key first.", Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(app.zerodhaAdapter.buildOfficialLoginUrl(zKey))))
            }
        })
        secRow.addView(spaceH(6))
        secRow.addView(actionButton("REVOKE ALL SECRETS", "#B91C1C", "#FFFFFF") {
            app.credentialVault.revokeAllCredentials()
            app.zerodhaAdapter.configureCredentials("", "")
            app.repository.updateEngineFlags(dataFeedMode = DataFeedMode.HISTORICAL_REPLAY)
            Toast.makeText(this, "All credentials wiped and Keystore key rotated.", Toast.LENGTH_LONG).show()
            renderActiveWorkspace()
        })
        col.addView(secRow)
        col.addView(spaceV(6))
        col.addView(tvConnResult)
        col.addView(spaceV(14))

        // 2. End-of-Day Intelligence Report
        col.addView(sectionHeader("END-OF-DAY SESSION INTELLIGENCE REPORTS"))
        val tvEod = monoBlock("Generate or inspect End-of-Day Intelligence Reports (Proposed hypotheses are NEVER auto-deployed).")
        col.addView(actionButton("GENERATE TODAY'S EOD INTELLIGENCE REPORT", "#4F46E5", "#FFFFFF") {
            lifecycleScope.launch(Dispatchers.IO) {
                val candles = app.repository.loadCompletedCandles("NIFTYBEES", "NSE", Timeframe.M15, 250)
                val dateIst = candles.lastOrNull()?.let { NseSessionCalendar.tradingDateIst(it.openTimeMs) }
                    ?: NseSessionCalendar.tradingDateIst(System.currentTimeMillis())
                val rep = app.coordinator.eodGenerator.generateForSession(dateIst, "NIFTYBEES", candles)
                val formatted = """
                    Report ID     : ${rep.reportId} (${rep.tradingDateIst})
                    Market Summary: ${rep.marketBehaviourSummary}
                    Sim Trades    : ${rep.totalSimulatedTrades} | Gross ₹${f2(rep.grossPnlInr)} | Net ₹${f2(rep.netPnlInr)}
                    AI Accuracy   : ${rep.aiAccuracyScore?.let { String.format("%.1f%%", it) } ?: "N/A (No AI-assisted closed trades)"}
                    API Spend     : $${String.format("%.4f", rep.apiSpendUsd)} USD
                    Missed Opps   : ${rep.missedOpportunitiesJson}
                    Risk Gate     : ${rep.riskEffectivenessJson}
                    Backtest Ideas: ${rep.proposedBacktestHypothesesJson}
                """.trimIndent()
                withContext(Dispatchers.Main) { tvEod.text = formatted }
            }
        })
        col.addView(spaceV(6))
        col.addView(tvEod)
        col.addView(spaceV(14))

        // 3. Live Tablet Hardware & OS Compatibility Report
        col.addView(sectionHeader("RUNTIME TABLET HARDWARE & COMPATIBILITY REPORT"))
        val hw = DeviceCompatibilityInspector.inspect(this)
        col.addView(
            monoBlock(
                "Device        : ${hw.manufacturerAndModel}\n" +
                    "Android OS    : Android ${hw.androidRelease} (API ${hw.sdkInt} — minSdk=27 Supported)\n" +
                    "CPU ABIs      : ${hw.supportedAbis.joinToString()}\n" +
                    "Memory (RAM)  : ${hw.availableRamMb} MB free / ${hw.totalRamMb} MB total\n" +
                    "Free Storage  : ${hw.freeStorageMb} MB\n" +
                    "Display Class : sw${hw.smallestScreenWidthDp}dp (Tablet Class: ${hw.isTabletLayoutClass})\n" +
                    "OS Background : ${hw.backgroundLimitationNote}"
            )
        )

        scroll.addView(col)
        return scroll
    }

    // ========================================================================
    // KIOSK FULLSCREEN / SCREEN PINNING (Without Bypassing Android Security)
    // ========================================================================
    private fun toggleKioskFullscreen() {
        kioskImmersiveActive = !kioskImmersiveActive
        if (kioskImmersiveActive) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.let {
                    it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    )
            }
            // Standard Android user-consented screen pinning (never bypasses device lockscreen/security)
            runCatching { startLockTask() }
            btnKioskMode.text = "EXIT KIOSK"
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
            runCatching { stopLockTask() }
            btnKioskMode.text = "KIOSK PIN"
        }
    }

    private fun startPeriodicTelemetryRefresh() {
        uiRefreshJob?.cancel()
        uiRefreshJob = lifecycleScope.launch {
            while (isActive) {
                if (activeTab == WorkspaceTab.COMMAND_CENTRE) {
                    refreshCommandCentreData()
                }
                delay(5_000L)
            }
        }
    }

    override fun onDestroy() {
        replayAutoPlayJob?.cancel()
        uiRefreshJob?.cancel()
        lifecycleScope.cancel()
        super.onDestroy()
    }

    // ========================================================================
    // UI Styling Helpers
    // ========================================================================
    private fun cardColumn(weight: Float, fillHeight: Boolean): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#111621", "#232E42")
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = if (fillHeight) {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }

    private fun sectionHeader(title: String): TextView = TextView(this).apply {
        text = title
        setTextColor(Color.parseColor("#38BDF8"))
        textSize = 12f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setPadding(0, 0, 0, dp(4))
    }

    private fun monoBlock(content: String): TextView = TextView(this).apply {
        text = content
        setTextColor(Color.parseColor("#E6EDF7"))
        textSize = 11.5f
        typeface = Typeface.MONOSPACE
        background = roundedBg("#171E2C", "#232E42")
        setPadding(dp(8), dp(8), dp(8), dp(8))
    }

    private fun pillBadge(label: String, bgHex: String, fgHex: String): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.parseColor(fgHex))
        textSize = 11f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        background = roundedBg(bgHex, "#334155")
        setPadding(dp(8), dp(4), dp(8), dp(4))
    }

    private fun actionButton(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor(fgHex))
            textSize = 11.5f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedBg(bgHex, "#334155")
            setOnClickListener { onClick() }
        }

    private fun styledInput(hintText: String, initialValue: String, numeric: Boolean = false, password: Boolean = false): EditText =
        EditText(this).apply {
            hint = hintText
            setHintTextColor(Color.parseColor("#64748B"))
            setText(initialValue)
            setTextColor(Color.parseColor("#E6EDF7"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            background = roundedBg("#171E2C", "#334155")
            setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                numeric -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                else -> InputType.TYPE_CLASS_TEXT
            }
        }

    private fun roundedBg(fillHex: String, strokeHex: String): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(6).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun dividerLine(): View = View(this).apply {
        setBackgroundColor(Color.parseColor("#1E293B"))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun spaceH(dpVal: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(dpVal), 1)
    }

    private fun spaceV(dpVal: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(dpVal))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun f1(v: Double): String = String.format(java.util.Locale.US, "%.1f", v)
    private fun f2(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
    private fun f1n(v: Double?): String = if (v == null) "N/A" else f1(v)
    private fun f2n(v: Double?): String = if (v == null) "N/A" else f2(v)
}
