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
import com.tradeos.ai.core.security.CredentialKeys
import com.tradeos.ai.core.security.CredentialVault
import com.tradeos.ai.data.db.TradeOsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Anthropic Claude AI Intelligence & Intelligent API Budget Engine (Sections 7 & 8).
 *
 * Key Guarantees:
 * - Supports BOTH protected TradeOS Backend proxy (`/api/v1/ai/...`) and direct official Anthropic HTTPS API (`https://api.anthropic.com/v1/...`).
 * - Discovers supported models dynamically via `/v1/models` and prioritizes cost-efficient Claude Haiku models without hardcoding an unverified ID.
 * - Event-driven invocation ONLY (never sends raw ticks or screenshots).
 * - Compact numerical snapshot compression + SHA-256 duplicate request suppression + 15m TTL cache.
 * - Enforces daily and $5.00 USD overall spending caps; gracefully suspends AI when reached while local simulation continues.
 * - Exposes ZERO order-execution tools to Claude.
 */
class AnthropicIntelligenceEngine(
    private val repository: TradeOsRepository,
    private val credentialVault: CredentialVault,
    private val anthropicBaseUrl: String = "https://api.anthropic.com",
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build(),
    private val gson: Gson = Gson()
) {
    companion object {
        private const val ANTHROPIC_VERSION = "2023-06-01"
        private const val MAX_RETRIES = 1 // Strict retry cap to protect $5.00 budget
        private const val DEFAULT_MAX_OUTPUT_TOKENS = 600
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        // Conservative Haiku-tier pricing estimate ($1.00 / 1M input, $5.00 / 1M output covers Claude Haiku 3.5 / 4.5 tiers safely)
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

    /**
     * Event-driven AI gate (Section 8): determines if a Claude invocation is genuinely warranted.
     */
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

        // Check open position thesis invalidation proximity
        for (pos in openPositions) {
            val distPct = kotlin.math.abs(snapshot.closePrice - pos.invalidationLevel) / snapshot.closePrice
            if (distPct <= 0.0025) {
                return AiTriggerReason.THESIS_INVALIDATION
            }
        }

        // Material market structure event
        if (snapshot.structure.latestEvent != StructureEvent.NONE) {
            return AiTriggerReason.MARKET_STRUCTURE_CHANGE
        }

        // Significant support or resistance test
        val nearSupport = snapshot.supportZones.any { snapshot.closePrice in it.lowerBound..it.upperBound }
        val nearResistance = snapshot.resistanceZones.any { snapshot.closePrice in it.lowerBound..it.upperBound }
        if (isNew15mCandleClosed && (nearSupport || nearResistance)) {
            return AiTriggerReason.SUPPORT_RESISTANCE_EVENT
        }

        // New 15m candle closed AND a local quantitative setup warrants review
        if (isNew15mCandleClosed && hasCandidateStrategySetup) {
            return AiTriggerReason.CANDLE_15M_SETUP
        }

        return null
    }

    /**
     * Discovers available Anthropic models dynamically via official GET /v1/models (or protected backend proxy)
     * and highlights cost-efficient Claude Haiku models.
     */
    suspend fun discoverSupportedModels(): AiResult<List<DiscoveredModel>> = withContext(Dispatchers.IO) {
        val backendUrl = credentialVault.getSecret(CredentialKeys.BACKEND_BASE_URL)?.trim()?.trimEnd('/')
        val backendToken = credentialVault.getSecret(CredentialKeys.BACKEND_BEARER_TOKEN)?.trim()
        val directApiKey = credentialVault.getSecret(CredentialKeys.ANTHROPIC_API_KEY)?.trim()

        val req = when {
            !backendUrl.isNullOrBlank() && !backendToken.isNullOrBlank() -> {
                Request.Builder()
                    .url("$backendUrl/api/v1/ai/models")
                    .header("Authorization", "Bearer $backendToken")
                    .get()
                    .build()
            }
            !directApiKey.isNullOrBlank() -> {
                Request.Builder()
                    .url("$anthropicBaseUrl/v1/models")
                    .header("x-api-key", directApiKey)
                    .header("anthropic-version", ANTHROPIC_VERSION)
                    .get()
                    .build()
            }
            else -> return@withContext AiResult.MissingCredentials("Configure Anthropic API key or Protected Backend URL in Settings.")
        }

        try {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext AiResult.ApiError(
                        CredentialKeys.sanitizeLogMessage("Model discovery HTTP ${resp.code}: ${body.take(160)}", listOf(directApiKey, backendToken))
                    )
                }
                val root = JsonParser.parseString(body).asJsonObject
                val arr = root.getAsJsonArray("data") ?: JsonArray()
                val models = arr.mapNotNull { el ->
                    val o = el.asJsonObject
                    val id = o.get("id")?.asString ?: return@mapNotNull null
                    val name = o.get("display_name")?.asString ?: id
                    DiscoveredModel(
                        id = id,
                        displayName = name,
                        isHaikuCostEfficient = id.contains("haiku", ignoreCase = true)
                    )
                }.sortedByDescending { it.isHaikuCostEfficient }

                if (models.isEmpty()) {
                    return@withContext AiResult.ApiError("No supported models returned by Anthropic API.")
                }

                // Auto-select first discovered Haiku model if user hasn't chosen one yet
                val configured = credentialVault.getSecret(CredentialKeys.ANTHROPIC_MODEL_ID)
                if (configured.isNullOrBlank()) {
                    val bestHaiku = models.firstOrNull { it.isHaikuCostEfficient } ?: models.first()
                    credentialVault.putSecret(CredentialKeys.ANTHROPIC_MODEL_ID, bestHaiku.id)
                    cachedSelectedModel = bestHaiku.id
                }
                AiResult.Success(models)
            }
        } catch (e: Exception) {
            AiResult.ApiError(CredentialKeys.sanitizeLogMessage("Model discovery failed: ${e.message}", listOf(directApiKey, backendToken)))
        }
    }

    suspend fun testConnection(): AiResult<String> {
        return when (val res = discoverSupportedModels()) {
            is AiResult.Success -> {
                val chosen = credentialVault.getSecret(CredentialKeys.ANTHROPIC_MODEL_ID)
                    ?: res.data.first().id
                AiResult.Success("Connected (${res.data.size} models available; active: $chosen)")
            }
            is AiResult.MissingCredentials -> res
            is AiResult.ApiError -> res
            is AiResult.RejectedOutput -> res
            is AiResult.SuspendedByBudget -> res
        }
    }

    /**
     * Executes compact, event-driven market interpretation within USD budget limits.
     */
    suspend fun requestMarketInterpretation(
        trigger: AiTriggerReason,
        candles: List<Candle>,
        snapshot: IndicatorSnapshot,
        openPositions: List<SimulatedPosition>,
        resolvedAiTradeCount: Int = 0,
        nowMs: Long = System.currentTimeMillis()
    ): AiResult<AiMarketInterpretation> = withContext(Dispatchers.IO) {
        // 1. Pre-flight budget check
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

        // 2. Build compact numerical snapshot & check duplicate/TTL cache
        val compactPrompt = buildCompactSnapshotPayload(trigger, candles.takeLast(12), snapshot, openPositions)
        val requestHash = sha256Hex("${snapshot.symbol}:${snapshot.timeframe.code}:${snapshot.candleCloseTimeMs}:${trigger.name}:$compactPrompt")

        if (trigger != AiTriggerReason.MANUAL_USER_REQUEST) {
            val cachedJson = repository.findCachedValidAiResponse(requestHash, maxAgeMs = 15L * 60_000L, nowMs = nowMs)
            if (cachedJson != null) {
                val cachedObj = runCatching { gson.fromJson(cachedJson, AiMarketInterpretation::class.java) }.getOrNull()
                if (cachedObj != null) {
                    return@withContext AiResult.Success(cachedObj.copy(fromCache = true))
                }
            }
        }

        // 3. Resolve model dynamically (never hardcode an unverified model ID)
        var modelId = credentialVault.getSecret(CredentialKeys.ANTHROPIC_MODEL_ID)?.takeIf { it.isNotBlank() }
            ?: cachedSelectedModel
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

        // 4. Pre-flight request cost estimation
        val estInputTokens = (compactPrompt.length / 4).coerceAtLeast(180) + 220
        val maxOutputTokens = repository.getIntConfig("ai_max_output_tokens", DEFAULT_MAX_OUTPUT_TOKENS)
        val preflightCostUsd = estimateCostUsd(modelId!!, estInputTokens, maxOutputTokens)
        if (preflightCostUsd > budget.remainingTotalUsd) {
            return@withContext AiResult.SuspendedByBudget(
                "Estimated request cost ($${String.format("%.4f", preflightCostUsd)}) exceeds remaining budget ($${String.format("%.4f", budget.remainingTotalUsd)})."
            )
        }

        // 5. Execute HTTPS request (via Protected Backend if configured, else direct Anthropic API)
        val systemPrompt = """
            You are the quantitative research analyst module inside TradeOS AI (SIMULATED PAPER TRADING ONLY on NSE:NIFTYBEES).
            You have NO live order execution capability. Analyze ONLY the structured numerical market snapshot provided.
            Return STRICT JSON ONLY (no markdown fences, no hidden reasoning prose) matching this exact schema:
            {
              "market_regime": "TRENDING|RANGING|HIGH_VOLATILITY|LOW_VOLATILITY|UNCERTAIN",
              "classification": "BUY|SELL|HOLD",
              "entry_zone_low": number_or_null,
              "entry_zone_high": number_or_null,
              "invalidation_level": number_or_null,
              "illustrative_stop_loss": number_or_null,
              "illustrative_target": number_or_null,
              "risk_assessment": "concise risk summary",
              "supporting_observations": ["..."],
              "contradictory_observations": ["..."],
              "data_timestamp_ms": ${snapshot.candleCloseTimeMs},
              "invalidation_conditions": ["..."],
              "concise_explanation": "evidence-based summary <= 3 sentences",
              "uncalibrated_confidence": 0.0_to_1.0
            }
        """.trimIndent()

        var attempt = 0
        var lastError = "Unknown AI error"
        while (attempt <= MAX_RETRIES) {
            attempt++
            val callOutcome = dispatchMessagesCall(modelId, systemPrompt, compactPrompt, maxOutputTokens)
            when (callOutcome) {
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
                            val serialized = gson.toJson(validation.interpretation)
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
                                structuredResponseJson = serialized,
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

        val req = when {
            !backendUrl.isNullOrBlank() && !backendToken.isNullOrBlank() -> {
                Request.Builder()
                    .url("$backendUrl/api/v1/ai/analyze")
                    .header("Authorization", "Bearer $backendToken")
                    .post(gson.toJson(payload).toRequestBody(JSON_MEDIA))
                    .build()
            }
            !directKey.isNullOrBlank() -> {
                Request.Builder()
                    .url("$anthropicBaseUrl/v1/messages")
                    .header("x-api-key", directKey)
                    .header("anthropic-version", ANTHROPIC_VERSION)
                    .post(gson.toJson(payload).toRequestBody(JSON_MEDIA))
                    .build()
            }
            else -> return RawCallResult.MissingAuth("Anthropic API key not configured.")
        }

        return try {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val safeMsg = CredentialKeys.sanitizeLogMessage(
                        "Anthropic HTTP ${resp.code}: ${body.take(180)}",
                        listOf(directKey, backendToken)
                    )
                    return RawCallResult.Failure(safeMsg, retryable = resp.code in listOf(429, 500, 502, 503, 529))
                }
                val root = JsonParser.parseString(body).asJsonObject
                val contentArr = root.getAsJsonArray("content")
                val text = contentArr?.firstOrNull()?.asJsonObject?.get("text")?.asString
                    ?: root.get("text")?.asString.orEmpty()
                val usage = root.getAsJsonObject("usage")
                val inTok = usage?.get("input_tokens")?.asInt ?: (userContent.length / 4)
                val outTok = usage?.get("output_tokens")?.asInt ?: (text.length / 4)
                RawCallResult.Success(text, inTok, outTok)
            }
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

        return """
            {"sym":"${s.symbol}","exch":"NSE","tf":"${s.timeframe.code}","ts":${s.candleCloseTimeMs},"src":"$sourceQuality","trig":"${trigger.name}",
            "px":${f2(s.closePrice)},"dir":"${s.direction.name}","reg":"${s.regime.name}","vol_cls":"${s.volatilityClassification}",
            "ind":{"ema9":${f2n(s.ema9)},"ema20":${f2n(s.ema20)},"ema50":${f2n(s.ema50)},"ema200":${f2n(s.ema200)},"rsi14":${f2n(s.rsi14)},"macd_h":${f2n(s.macdHistogram)},"vwap":${f2n(s.vwap)},"atr14":${f2n(s.atr14)},"rvol":${f2n(s.relativeVolume)},"adx":${f2(s.trendStrengthScore)}},
            "struct":"${s.structure.latestEvent.name}","sup":"$sup","res":"$res","mtf_ok":${s.multiTimeframe?.confirmed ?: false},
            "sim_pos":"$pos","bars_ohlcv":"$compactBars"}
        """.trimIndent().replace("\n", "")
    }

    private fun f2(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
    private fun f2n(v: Double?): String = if (v == null) "null" else f2(v)

    private fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
