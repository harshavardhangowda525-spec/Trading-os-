package com.tradeos.ai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.tradeos.ai.R
import com.tradeos.ai.TradeOsApplication
import com.tradeos.ai.core.model.DataFeedMode
import com.tradeos.ai.core.model.Timeframe
import com.tradeos.ai.core.time.NseSessionCalendar
import com.tradeos.ai.domain.quant.CandleAggregator
import com.tradeos.ai.ui.CommandCentreActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.ZonedDateTime

/**
 * Persistent Market Monitoring Foreground Service (Section 4 & Section 12).
 *
 * - Runs with a visible persistent notification across Android 8.1 (API 27) through Android 15/16 (API 35/36).
 * - Automatically recovers market WebSocket & historical synchronization when network connectivity returns.
 * - Executes the 15-step autonomous monitoring loop during NSE sessions without continuous user prompting.
 * - Never falsely claims operation when stopped, offline, or restricted by OS shutdown.
 */
class MarketMonitorForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "tradeos_autonomous_monitor"
        const val NOTIFICATION_ID = 4101
        const val ACTION_START = "com.tradeos.ai.action.START_MONITOR"
        const val ACTION_STOP = "com.tradeos.ai.action.STOP_MONITOR"
        const val ACTION_EMERGENCY_STOP = "com.tradeos.ai.action.EMERGENCY_STOP"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, MarketMonitorForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MarketMonitorForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorLoopJob: Job? = null
    private var tickCollectorJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        registerNetworkRecoveryCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as TradeOsApplication
        when (intent?.action) {
            ACTION_EMERGENCY_STOP -> {
                serviceScope.launch {
                    app.coordinator.triggerEmergencyStop(engage = true)
                    updateNotification("EMERGENCY STOP ENGAGED", "All new simulated trades suspended.")
                }
                return START_STICKY
            }
            ACTION_STOP -> {
                isRunning = false
                app.zerodhaAdapter.disconnectWebSocket()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val initialNotif = buildNotification(
            title = "TradeOS AI — Autonomous Paper Monitor Active",
            body = "Initialising NSE:NIFTYBEES state & verifying session..."
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, initialNotif)
        }

        isRunning = true
        startAutonomousMonitorLoop(app)
        return START_STICKY
    }

    private fun startAutonomousMonitorLoop(app: TradeOsApplication) {
        if (monitorLoopJob?.isActive == true) return

        val aggregator = CandleAggregator(
            instrumentToken = 2707457L,
            symbol = "NIFTYBEES",
            exchange = "NSE",
            timeframe = Timeframe.M15
        )

        tickCollectorJob?.cancel()
        tickCollectorJob = serviceScope.launch {
            app.zerodhaAdapter.tickStream.collect { tick ->
                val completedBar = aggregator.onTick(tick)
                if (completedBar != null) {
                    app.repository.upsertCandles(listOf(completedBar))
                    val series = app.repository.loadCompletedCandles("NIFTYBEES", "NSE", Timeframe.M15, 250)
                    app.coordinator.runAutonomousCycle(series)
                }
            }
        }

        monitorLoopJob = serviceScope.launch {
            app.coordinator.restoreAfterRestart()
            while (isActive) {
                val nowMs = System.currentTimeMillis()
                val runtime = app.repository.getRuntimeState()
                val session = NseSessionCalendar.getSessionState(nowMs)

                if (runtime.emergencyStopActive) {
                    updateNotification(
                        "TradeOS AI — EMERGENCY STOP ACTIVE",
                        "Paper entries halted | Cash ₹${String.format("%.0f", runtime.virtualCashInr)}"
                    )
                    delay(15_000L)
                    continue
                }

                if (app.zerodhaAdapter.hasCredentials() && NseSessionCalendar.isMarketOpenForMonitoring(nowMs)) {
                    app.repository.logActivity("MARKET_DATA", "Retrieving market data (NSE:NIFTYBEES Live Kite)", "{}", "INFO", nowMs = nowMs)
                    when (val instRes = app.zerodhaAdapter.resolveNiftyBeesInstrument()) {
                        is com.tradeos.ai.data.zerodha.ZerodhaKiteAdapter.AdapterResult.Success -> {
                            val token = instRes.value.instrumentToken
                            if (app.zerodhaAdapter.connectionHealth.value != com.tradeos.ai.core.model.ConnectionHealth.CONNECTED) {
                                app.zerodhaAdapter.connectWebSocket(listOf(token))
                            }
                            val toIst = ZonedDateTime.now(NseSessionCalendar.IST_ZONE)
                            val fromIst = toIst.minusDays(7)
                            val hist = app.zerodhaAdapter.fetchHistoricalCandles(token, "NIFTYBEES", "NSE", Timeframe.M15, fromIst, toIst)
                            if (hist is com.tradeos.ai.data.zerodha.ZerodhaKiteAdapter.AdapterResult.Success && hist.value.isNotEmpty()) {
                                app.repository.updateEngineFlags(dataFeedMode = DataFeedMode.ZERODHA_LIVE)
                                app.coordinator.runAutonomousCycle(hist.value, nowMs)
                                val ltp = hist.value.last().close
                                updateNotification(
                                    "TradeOS AI [LIVE SIMULATED] — NIFTYBEES ₹${String.format("%.2f", ltp)}",
                                    "State: ${app.repository.getRuntimeState().lifecycleState} | NSE $session"
                                )
                            }
                        }
                        is com.tradeos.ai.data.zerodha.ZerodhaKiteAdapter.AdapterResult.SessionExpired -> {
                            app.repository.updateEngineFlags(dataFeedMode = DataFeedMode.OFFLINE_PAUSED)
                            app.repository.logActivity("SECURITY", instRes.message, "{}", "WARNING", nowMs = nowMs)
                            updateNotification("TradeOS AI — Zerodha Session Expired", "Re-authenticate Kite token in Settings.")
                        }
                        else -> {
                            updateNotification("TradeOS AI — Degraded Feed", "Retrying authorised market connection...")
                        }
                    }
                    delay(30_000L)
                } else {
                    // Outside NSE hours or operating in Offline Historical Replay mode
                    val modeLabel = if (app.zerodhaAdapter.hasCredentials()) "NSE $session" else "OFFLINE REPLAY MODE"
                    val openCount = app.repository.getOpenPositions().size
                    updateNotification(
                        "TradeOS AI [$modeLabel] (Paper Only)",
                        "Open Sim Positions: $openCount | Cash: ₹${String.format("%.0f", runtime.virtualCashInr)}"
                    )
                    delay(45_000L)
                }
            }
        }
    }

    private fun registerNetworkRecoveryCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val app = application as TradeOsApplication
                serviceScope.launch {
                    if (app.zerodhaAdapter.hasCredentials() && NseSessionCalendar.isMarketOpenForMonitoring(System.currentTimeMillis())) {
                        val inst = app.zerodhaAdapter.resolveNiftyBeesInstrument()
                        if (inst is com.tradeos.ai.data.zerodha.ZerodhaKiteAdapter.AdapterResult.Success) {
                            app.zerodhaAdapter.connectWebSocket(listOf(inst.value.instrumentToken))
                            app.repository.logActivity("MARKET_DATA", "Network restored — re-established Kite market stream", "{}", "INFO")
                        }
                    }
                }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }
        networkCallback = cb
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "TradeOS Autonomous Market Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent foreground telemetry for autonomous NIFTYBEES paper-trading simulation."
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(title: String, body: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(title, body))
    }

    private fun buildNotification(title: String, body: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, CommandCentreActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val killIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MarketMonitorForegroundService::class.java).apply { action = ACTION_EMERGENCY_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tradeos_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "EMERGENCY STOP", killIntent)
            .build()
    }

    override fun onDestroy() {
        isRunning = false
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        networkCallback?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
        serviceScope.cancel()
        super.onDestroy()
    }
}
