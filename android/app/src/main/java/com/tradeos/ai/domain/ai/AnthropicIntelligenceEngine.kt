package com.tradeos.ai.domain.ai

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.tradeos.ai.core.model.AiMarketInterpretation
import com.tradeos.ai.core.model.AiTriggerReason
import com.tradeos.ai.core.model.Candle
import com.tradeos.ai.core.model.IndicatorSnapshot
import com.tradeos.ai.core.model.SimulatedPosition
import com.tradeos.ai.core.model.StructureEvent
import com.tradeos.ai.core.network.LiteHttpClient
import com.tradeos.ai.core.security.CredentialKeys
import com.tradeos.ai.core.security.CredentialVault
import com.tradeos.ai.data.db.TradeOsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/**
 * Anthropic Claude AI Intelligence & Intelligent API Budget Engine (API 21+ Ultra-Lite Edition).
 * Uses zero-bloat native HTTPS transport (`LiteHttpClient`) while preserving dynamic Haiku discovery,
 * SHA-256 snapshot deduplication, and hard $5.00 USD budget enforcement.
 */
class AnthropicIntelligenceEngine(
    private val repository: TradeOsRepository,
    private val credentialVault: CredentialVault,
    private val anthropicBaseUrl: String = "https://api.anthropic.com",
    private val gson: Gson = Gson()
) {
    companion object {
        private const val ANTHROPIC_VERSION = "2023-06-01"
        private const val MAX_RETRIES = 1
        private const val DEFAULT_MAX_OUTPUT_TOKENS = 600

        fun estimateCostUsd(modelId: String, inputTokens: Int, outputTokens: Int): Double {
            val lower = modelId.lowercase()
            val (inPerMillion, outPerMillion) = when {
                lower.contains("3-haiku") -> 0.25 to 1.25
                lower.contains("haiku") -> 1.00 to 5.00
                lower.contains("sonnet") -> 3.00 to 15.00
                else -> 1.00 to 5.00
            }
            return ((inputTokens / 1_000_000.0) * inPerMillion) + ((outputTokens / 1_000_000.0) * outPerMillion)
        }
    }

    data class DiscoveredModel(
        val id: String,
        val displayName: String,
        val isHaikuCostEfficient: Boolean
    )

    sealed class AiResult<out T> {
        data class Success<T>(val data: T) : AiResult<T>()
        data class SuspendedByBudget(val reason: String) : AiResult<Nothing>()
        data class MissingCredentials(val reason: String) : AiResult<Nothing>()
        data class RejectedOutput(val reason: String) : AiResult<Nothing>()
        data class ApiError(val message: String) : AiResult<Nothing>()
    }

    @Volatile
    private var cachedSelectedModel: String? = null

    fun determineTriggerIfWarranted(
        isNew15mCandleClosed: Boolean,
        snapshot: IndicatorSnapshot,
        hasCandidateStrategySetup: Boolean,
        openPositions: List<SimulatedPosition>,
        isEndOfSession: Boolean = false,
        manualUserRequest: Boolean = false
    ): AiTriggerReason? {
        if (manualUserRequest) return AiTriggerReason.MANUAL_USER_REQUEST
        if (isEndOfSession) return AiTriggerReason.END_OF_DAY_REPORT

        for (pos in openPositions) {
            val distPct = kotlin.math.abs(snapshot.closePrice - pos.invalidationLevel) / snapshot.closePrice
            if (distPct <= 0.0025) return AiTriggerReason.THESIS_INVALIDATION
        }
        if (snapshot.structure.latestEvent != StructureEvent.NONE) {
            return AiTriggerReason.MARKET_STRUCTURE_CHANGE
        }
        val nearSupport = snapshot.supportZones.any { snapshot.closePrice in it.lowerBound..it.upperBound }
        val nearResistance = snapshot.resistanceZones.any { snapshot.closePrice in it.upperBound.coerceAtLeast(it.lowerBound).let { _ -> it.lowerBound..it.upperBound } }
        if (isNew15mCandleClosed && (nearSupport || nearResistance)) {
            return AiTriggerReason.SUPPORT_RESISTANCE_EVENT
        }
        if (isNew15mCandleClosed && hasCandidateStrategySetup) {
            return AiTriggerReason.CANDLE_15M_SETUP
        }
        return null
    }

    suspend fun discoverSupportedModels(): AiResult<List<DiscoveredModel>> = withContext(Dispatchers.IO) {
        val backendUrl = credentialVault.getSecret(CredentialKeys.BACKEND_BASE_URL)?.trim()?.trimEnd('/')
        val backendToken = credentialVault.getSecret(CredentialKeys.BACKEND_BEARER_TOKEN)?.trim()
        val directApiKey = credentialVault.getSecret(CredentialKeys.ANTHROPIC_API_KEY)?.trim()

        val (url, headers) = when {
            !backendUrl.isNullOrBlank() && !backendToken.isNullOrBlank() ->
                "$backendUrl/api/v1/ai/models" to mapOf("Authorization" to "Bearer $backendToken")
            !directApiKey.isNullOrBlank() ->
                "$anthropicBaseUrl/v1/models" to mapOf("x-api-key" to directApiKey, "anthropic-version" to ANTHROPIC_VERSION)
            else -> return@withContext AiResult.MissingCredentials("Configure Anthropic API key or Protected Backend URL in Settings.")
        }

        try {
            val resp = LiteHttpClient.get(url, headers)
            if (!resp.isSuccessful) {
                return@withContext AiResult.ApiError(
                    CredentialKeys.sanitizeLogMessage("Model discovery HTTP ${resp.code}: ${resp.body.take(160)}", listOf(directApiKey, backendToken))
                )
            }
            val root = JsonParser.parseString(resp.body).asJsonObject
            val arr = root.getAsJsonArray("data") ?: JsonArray()
            val models = arr.mapNotNull { el ->
                val o = el.asJsonObject
                val id = o.get("id")?.asString ?: return@mapNotNull null
                val name = o.get("display_name")?.asString ?: id
                DiscoveredModel(id, name, id.contains("haiku", ignoreCase = true))
            }.sortedByDescending { it.isHaikuCostEfficient }

            if (models.isEmpty()) return@withContext AiResult.ApiError("No supported models returned by Anthropic API.")

            val configured = credentialVault.getSecret(CredentialKeys.ANTHROPIC_MODEL_ID)
            if (configured.isNullOrBlank()) {
                val bestHaiku = models.firstOrNull { it.isHaikuCostEfficient } ?: models.first()
                credentialVault.putSecret(CredentialKeys.ANTHROPIC_MODEL_ID, bestHaiku.id)
                cachedSelectedModel = bestHaiku.id
            }
            AiResult.Success(models)
        } catch (e: Exception) {
            AiResult.ApiError(CredentialKeys.sanitizeLogMessage("Model discovery failed: ${e.message}", listOf(directApiKey, backendToken)))
        }
    }

    suspend fun requestMarketInterpretation(
        trigger: AiTriggerReason,
        candles: List<Candle>,
        snapshot: IndicatorSnapshot,
        openPositions: List<SimulatedPosition>,
        resolvedAiTradeCount: Int = 0,
        nowMs: Long = System.currentTimeMillis()
    ): AiResult<AiMarketInterpretation> = withContext(Dispatchers.IO) {
        val budget = repository.getBudgetStatus(nowMs)
        if (budget.isSuspended) {
            repository.recordAiRequest(
                requestHash = "budget_suspended",
                triggerReason = trigger.name,
                modelId = "NONE",
                symbol = snapshot.symbol,
                timeframe = snapshot.timeframe.code,
                candleTimestampMs = snapshot.candleCloseTimeMs,
                inputTokens = 0,
                outputTokens = 0,
                estimatedCostUsd = 0.0,
                actualCostUsd = 0.0,
                cacheHit = false,
                validationStatus = "BUDGET_SUSPENDED",
                structuredResponseJson = null,
                errorMessage = budget.suspensionReason,
                nowMs = nowMs
            )
            return@withContext AiResult.SuspendedByBudget(budget.suspensionReason ?: "Budget exhausted")
        }

        val compactPrompt = buildCompactSnapshotPayload(trigger, candles.takeLast(12), snapshot, openPositions)
        val requestHash = sha256Hex("${snapshot.symbol}:${snapshot.timeframe.code}:${snapshot.candleCloseTimeMs}:${trigger.name}:$compactPrompt")

        if (trigger != AiTriggerReason.MANUAL_USER_REQUEST) {
            val cachedJson = repository.findCachedValidAiResponse(requestHash, maxAgeMs = 15L * 60_000L, nowMs = nowMs)
            if (cachedJson != null) {
                val cachedObj = runCatching { gson.fromJson(cachedJson, AiMarketInterpretation::class.java) }.getOrNull()
                if (cachedObj != null) return@withContext AiResult.Success(cachedObj.copy(fromCache = true))
            }
        }

        var modelId = credentialVault.getSecret(CredentialKeys.ANTHROPIC_MODEL_ID)?.takeIf { it.isNotBlank() } ?: cachedSelectedModel
        if (modelId.isNullOrBlank()) {
            when (val disc = discoverSupportedModels()) {
                is AiResult.Success -> {
                    modelId = (disc.data.firstOrNull { it.isHaikuCostEfficient } ?: disc.data.first()).id
                    cachedSelectedModel = modelId
                }
                is AiResult.MissingCredentials -> return@withContext disc
                is AiResult.ApiError -> return@withContext disc
                else -> return@withContext AiResult.MissingCredentials("No verified Anthropic model configured.")
            }
        }

        val estInputTokens = (compactPrompt.length / 4).coerceAtLeast(180) + 220
        val maxOutputTokens = repository.getIntConfig("ai_max_output_tokens", DEFAULT_MAX_OUTPUT_TOKENS)
        val preflightCostUsd = estimateCostUsd(modelId!!, estInputTokens, maxOutputTokens)
        if (preflightCostUsd > budget.remainingTotalUsd) {
            return@withContext AiResult.SuspendedByBudget(
                "Estimated request cost ($${String.format("%.4f", preflightCostUsd)}) exceeds remaining budget ($${String.format("%.4f", budget.remainingTotalUsd)})."
            )
        }

        val systemPrompt = """
            You are the quantitative research analyst module inside TradeOS AI (SIMULATED PAPER TRADING ONLY on NSE:NIFTYBEES).
            You have NO live order execution capability. Analyze ONLY the structured numerical market snapshot provided.
            Return STRICT JSON ONLY matching this exact schema:
            {"market_regime":"TRENDING|RANGING|HIGH_VOLATILITY|LOW_VOLATILITY|UNCERTAIN","classification":"BUY|SELL|HOLD","entry_zone_low":null,"entry_zone_high":null,"invalidation_level":null,"illustrative_stop_loss":null,"illustrative_target":null,"risk_assessment":"...","supporting_observations":["..."],"contradictory_observations":["..."],"data_timestamp_ms":${snapshot.candleCloseTimeMs},"invalidation_conditions":["..."],"concise_explanation":"...","uncalibrated_confidence":0.5}
        """.trimIndent()

        var attempt = 0
        var lastError = "Unknown AI error"
        while (attempt <= MAX_RETRIES) {
            attempt++
            when (val callOutcome = dispatchMessagesCall(modelId, systemPrompt, compactPrompt, maxOutputTokens)) {
                is RawCallResult.Success -> {
                    val actualCost = estimateCostUsd(modelId, callOutcome.inputTokens, callOutcome.outputTokens)
                    val validation = AiResponseValidator.validate(
                        rawModelText = callOutcome.text,
                        expectedCandleTimestampMs = snapshot.candleCloseTimeMs,
                        referencePrice = snapshot.closePrice,
                        modelUsed = modelId,
                        inputTokens = callOutcome.inputTokens,
                        outputTokens = callOutcome.outputTokens,
                        estimatedCostUsd = actualCost,
                        isConfidenceHistoricallyCalibrated = resolvedAiTradeCount >= 30
                    )
                    return@withContext when (validation) {
                        is AiResponseValidator.ValidationOutcome.Valid -> {
                            repository.recordAiRequest(
                                requestHash = requestHash,
                                triggerReason = trigger.name,
                                modelId = modelId,
                                symbol = snapshot.symbol,
                                timeframe = snapshot.timeframe.code,
                                candleTimestampMs = snapshot.candleCloseTimeMs,
                                inputTokens = callOutcome.inputTokens,
                                outputTokens = callOutcome.outputTokens,
                                estimatedCostUsd = preflightCostUsd,
                                actualCostUsd = actualCost,
                                cacheHit = false,
                                validationStatus = "VALID",
                                structuredResponseJson = gson.toJson(validation.interpretation),
                                errorMessage = null,
                                nowMs = nowMs
                            )
                            AiResult.Success(validation.interpretation)
                        }
                        is AiResponseValidator.ValidationOutcome.Rejected -> {
                            repository.recordAiRequest(
                                requestHash = requestHash,
                                triggerReason = trigger.name,
                                modelId = modelId,
                                symbol = snapshot.symbol,
                                timeframe = snapshot.timeframe.code,
                                candleTimestampMs = snapshot.candleCloseTimeMs,
                                inputTokens = callOutcome.inputTokens,
                                outputTokens = callOutcome.outputTokens,
                                estimatedCostUsd = preflightCostUsd,
                                actualCostUsd = actualCost,
                                cacheHit = false,
                                validationStatus = validation.code,
                                structuredResponseJson = null,
                                errorMessage = validation.reason,
                                nowMs = nowMs
                            )
                            AiResult.RejectedOutput("${validation.code}: ${validation.reason}")
                        }
                    }
                }
                is RawCallResult.MissingAuth -> return@withContext AiResult.MissingCredentials(callOutcome.msg)
                is RawCallResult.Failure -> {
                    lastError = callOutcome.msg
                    if (!callOutcome.retryable || attempt > MAX_RETRIES) break
                    delay(800L)
                }
            }
        }

        repository.recordAiRequest(
            requestHash = requestHash,
            triggerReason = trigger.name,
            modelId = modelId,
            symbol = snapshot.symbol,
            timeframe = snapshot.timeframe.code,
            candleTimestampMs = snapshot.candleCloseTimeMs,
            inputTokens = 0,
            outputTokens = 0,
            estimatedCostUsd = 0.0,
            actualCostUsd = 0.0,
            cacheHit = false,
            validationStatus = "API_ERROR",
            structuredResponseJson = null,
            errorMessage = lastError,
            nowMs = nowMs
        )
        AiResult.ApiError(lastError)
    }

    private sealed class RawCallResult {
        data class Success(val text: String, val inputTokens: Int, val outputTokens: Int) : RawCallResult()
        data class MissingAuth(val msg: String) : RawCallResult()
        data class Failure(val msg: String, val retryable: Boolean) : RawCallResult()
    }

    private fun dispatchMessagesCall(
        modelId: String,
        systemPrompt: String,
        userContent: String,
        maxTokens: Int
    ): RawCallResult {
        val backendUrl = credentialVault.getSecret(CredentialKeys.BACKEND_BASE_URL)?.trim()?.trimEnd('/')
        val backendToken = credentialVault.getSecret(CredentialKeys.BACKEND_BEARER_TOKEN)?.trim()
        val directKey = credentialVault.getSecret(CredentialKeys.ANTHROPIC_API_KEY)?.trim()

        val payload = JsonObject().apply {
            addProperty("model", modelId)
            addProperty("max_tokens", maxTokens)
            addProperty("temperature", 0.1)
            addProperty("system", systemPrompt)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", userContent)
                })
            })
        }

        val (url, headers) = when {
            !backendUrl.isNullOrBlank() && !backendToken.isNullOrBlank() ->
                "$backendUrl/api/v1/ai/analyze" to mapOf("Authorization" to "Bearer $backendToken")
            !directKey.isNullOrBlank() ->
                "$anthropicBaseUrl/v1/messages" to mapOf("x-api-key" to directKey, "anthropic-version" to ANTHROPIC_VERSION)
            else -> return RawCallResult.MissingAuth("Anthropic API key not configured.")
        }

        return try {
            val resp = LiteHttpClient.postJson(url, gson.toJson(payload), headers)
            if (!resp.isSuccessful) {
                val safeMsg = CredentialKeys.sanitizeLogMessage(
                    "Anthropic HTTP ${resp.code}: ${resp.body.take(180)}",
                    listOf(directKey, backendToken)
                )
                return RawCallResult.Failure(safeMsg, retryable = resp.code in listOf(429, 500, 502, 503, 529))
            }
            val root = JsonParser.parseString(resp.body).asJsonObject
            val text = root.getAsJsonArray("content")?.firstOrNull()?.asJsonObject?.get("text")?.asString
                ?: root.get("text")?.asString.orEmpty()
            val usage = root.getAsJsonObject("usage")
            val inTok = usage?.get("input_tokens")?.asInt ?: (userContent.length / 4)
            val outTok = usage?.get("output_tokens")?.asInt ?: (text.length / 4)
            RawCallResult.Success(text, inTok, outTok)
        } catch (e: Exception) {
            RawCallResult.Failure(
                CredentialKeys.sanitizeLogMessage("Network error calling Claude: ${e.message}", listOf(directKey, backendToken)),
                retryable = true
            )
        }
    }

    fun buildCompactSnapshotPayload(
        trigger: AiTriggerReason,
        recentCandles: List<Candle>,
        s: IndicatorSnapshot,
        openPositions: List<SimulatedPosition>
    ): String {
        val compactBars = recentCandles.joinToString(";") { c ->
            "${c.closeTimeMs}:${f2(c.open)},${f2(c.high)},${f2(c.low)},${f2(c.close)},${c.volume}"
        }
        val sup = s.supportZones.take(2).joinToString(",") { "${f2(it.lowerBound)}-${f2(it.upperBound)}(t=${it.touches})" }
        val res = s.resistanceZones.take(2).joinToString(",") { "${f2(it.lowerBound)}-${f2(it.upperBound)}(t=${it.touches})" }
        val pos = openPositions.joinToString(";") {
            "${it.side}:${it.quantity}@${f2(it.entryPrice)} SL=${f2(it.stopLossPrice)} TP=${f2(it.targetPrice)}"
        }
        val sourceQuality = recentCandles.lastOrNull()?.dataSource?.name ?: "UNKNOWN"

        return """{"sym":"${s.symbol}","exch":"NSE","tf":"${s.timeframe.code}","ts":${s.candleCloseTimeMs},"src":"$sourceQuality","trig":"${trigger.name}","px":${f2(s.closePrice)},"dir":"${s.direction.name}","reg":"${s.regime.name}","vol_cls":"${s.volatilityClassification}","ind":{"ema9":${f2n(s.ema9)},"ema20":${f2n(s.ema20)},"ema50":${f2n(s.ema50)},"ema200":${f2n(s.ema200)},"rsi14":${f2n(s.rsi14)},"macd_h":${f2n(s.macdHistogram)},"vwap":${f2n(s.vwap)},"atr14":${f2n(s.atr14)},"rvol":${f2n(s.relativeVolume)},"adx":${f2(s.trendStrengthScore)}},"struct":"${s.structure.latestEvent.name}","sup":"$sup","res":"$res","mtf_ok":${s.multiTimeframe?.confirmed ?: false},"sim_pos":"$pos","bars_ohlcv":"$compactBars"}"""
    }

    private fun f2(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
    private fun f2n(v: Double?): String = if (v == null) "null" else f2(v)

    private fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
