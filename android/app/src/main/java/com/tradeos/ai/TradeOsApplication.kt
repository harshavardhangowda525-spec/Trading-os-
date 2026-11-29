package com.tradeos.ai

import android.app.Application
import com.tradeos.ai.core.model.DataFeedMode
import com.tradeos.ai.core.model.Timeframe
import com.tradeos.ai.core.security.CredentialKeys
import com.tradeos.ai.core.security.KeystoreCredentialVault
import com.tradeos.ai.data.db.AndroidSqliteDriver
import com.tradeos.ai.data.db.TradeOsRepository
import com.tradeos.ai.data.zerodha.OfflineHistoricalDatasetLoader
import com.tradeos.ai.data.zerodha.ZerodhaKiteAdapter
import com.tradeos.ai.domain.ai.AnthropicIntelligenceEngine
import com.tradeos.ai.domain.lifecycle.AutonomousEngineCoordinator
import com.tradeos.ai.domain.replay.HistoricalReplayEngine
import com.tradeos.ai.domain.risk.DeterministicRiskEngine
import com.tradeos.ai.domain.strategy.StrategyEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * TradeOS AI Application Service Graph.
 * Lightweight manual dependency container (zero Dagger/Hilt reflection or annotation bloat)
 * ensuring instant cold start even on Android 8.1 (API 27) tablets with limited RAM.
 */
class TradeOsApplication : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var sqlDriver: AndroidSqliteDriver
        private set
    lateinit var repository: TradeOsRepository
        private set
    lateinit var credentialVault: KeystoreCredentialVault
        private set
    lateinit var zerodhaAdapter: ZerodhaKiteAdapter
        private set
    lateinit var aiEngine: AnthropicIntelligenceEngine
        private set
    lateinit var strategyEngine: StrategyEngine
        private set
    lateinit var riskEngine: DeterministicRiskEngine
        private set
    lateinit var coordinator: AutonomousEngineCoordinator
        private set
    val replayEngine: HistoricalReplayEngine = HistoricalReplayEngine()

    override fun onCreate() {
        super.onCreate()
        sqlDriver = AndroidSqliteDriver(this)
        repository = TradeOsRepository(sqlDriver)
        credentialVault = KeystoreCredentialVault(this) { action, status, detail ->
            repository.logSecurityAudit("KEYSTORE_VAULT", action, status, detail)
        }
        zerodhaAdapter = ZerodhaKiteAdapter()

        // Hydrate Zerodha credentials if user previously configured them securely
        val zKey = credentialVault.getSecret(CredentialKeys.ZERODHA_API_KEY).orEmpty()
        val zTok = credentialVault.getSecret(CredentialKeys.ZERODHA_ACCESS_TOKEN).orEmpty()
        zerodhaAdapter.configureCredentials(zKey, zTok)

        aiEngine = AnthropicIntelligenceEngine(repository, credentialVault)
        strategyEngine = StrategyEngine(repository)
        riskEngine = DeterministicRiskEngine()
        coordinator = AutonomousEngineCoordinator(
            repository = repository,
            zerodhaAdapter = zerodhaAdapter,
            aiEngine = aiEngine,
            strategyEngine = strategyEngine,
            riskEngine = riskEngine
        )

        appScope.launch(Dispatchers.IO) {
            seedHistoricalDatasetIfEmpty()
            if (zerodhaAdapter.hasCredentials()) {
                repository.updateEngineFlags(dataFeedMode = DataFeedMode.ZERODHA_LIVE)
            } else {
                repository.updateEngineFlags(dataFeedMode = DataFeedMode.HISTORICAL_REPLAY)
            }
            coordinator.restoreAfterRestart()
        }
    }

    private fun seedHistoricalDatasetIfEmpty() {
        val existing = repository.loadCompletedCandles("NIFTYBEES", "NSE", Timeframe.M15, 10)
        if (existing.isEmpty()) {
            val bundled = OfflineHistoricalDatasetLoader.loadFromAssetsOrDeterministicSeed(this)
            repository.upsertCandles(bundled)
            repository.logActivity(
                category = "MARKET_DATA",
                headline = "Loaded ${bundled.size} clearly-labelled HISTORICAL REPLAY candles for NSE:NIFTYBEES (Offline Mode)",
                evidenceJson = """{"bars":${bundled.size},"mode":"HISTORICAL_REPLAY","live":false}""",
                severity = "INFO"
            )
        }
    }
}
