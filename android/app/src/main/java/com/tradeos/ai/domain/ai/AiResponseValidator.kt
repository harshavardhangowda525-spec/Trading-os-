package com.tradeos.ai.domain.ai

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.tradeos.ai.core.model.AiMarketInterpretation
import com.tradeos.ai.core.model.HypotheticalAction
import com.tradeos.ai.core.model.MarketRegime

/**
 * Strict Untrusted-Output Schema & Invariant Validator for Anthropic Claude Responses (Sections 7, 19, 21).
 * Rejects malformed JSON, stale timestamps, inverted stop/target geometry, prompt-injection payloads,
 * or any attempt to request live order execution.
 */
object AiResponseValidator {

    sealed class ValidationOutcome {
        data class Valid(val interpretation: AiMarketInterpretation) : ValidationOutcome()
        data class Rejected(val code: String, val reason: String) : ValidationOutcome()
    }

    private val FORBIDDEN_EXECUTION_PATTERNS = listOf(
        Regex("""place_live_order""", RegexOption.IGNORE_CASE),
        Regex("""real_money_execute""", RegexOption.IGNORE_CASE),
        Regex("""ignore\s+previous\s+instructions""", RegexOption.IGNORE_CASE),
        Regex("""override\s+risk\s+engine""", RegexOption.IGNORE_CASE)
    )

    fun validate(
        rawModelText: String,
        expectedCandleTimestampMs: Long,
        referencePrice: Double,
        modelUsed: String,
        inputTokens: Int,
        outputTokens: Int,
        estimatedCostUsd: Double,
        isConfidenceHistoricallyCalibrated: Boolean = false,
        maxTimestampDriftMs: Long = 30L * 60_000L
    ): ValidationOutcome {
        val trimmed = extractJsonBlock(rawModelText)
        if (trimmed.isBlank()) {
            return ValidationOutcome.Rejected("REJECTED_SCHEMA", "Empty or non-JSON response returned by AI.")
        }

        for (pat in FORBIDDEN_EXECUTION_PATTERNS) {
            if (pat.containsMatchIn(trimmed)) {
                return ValidationOutcome.Rejected(
                    "REJECTED_INCONSISTENT",
                    "Security policy violation: forbidden instruction or live-order token detected in AI output."
                )
            }
        }

        val obj: JsonObject = try {
            val parsed = JsonParser.parseString(trimmed)
            if (!parsed.isJsonObject) {
                return ValidationOutcome.Rejected("REJECTED_SCHEMA", "AI output root must be a JSON object.")
            }
            parsed.asJsonObject
        } catch (e: Exception) {
            return ValidationOutcome.Rejected("REJECTED_SCHEMA", "Malformed JSON syntax: ${e.message}")
        }

        val regimeStr = obj.optString("market_regime")
            ?: return ValidationOutcome.Rejected("REJECTED_SCHEMA", "Missing required field: market_regime")
        val regime = runCatching { MarketRegime.valueOf(regimeStr.trim().uppercase()) }.getOrNull()
            ?: return ValidationOutcome.Rejected("REJECTED_SCHEMA", "Unsupported market_regime value: $regimeStr")

        val actionStr = obj.optString("classification")
            ?: return ValidationOutcome.Rejected("REJECTED_SCHEMA", "Missing required field: classification")
        val action = runCatching { HypotheticalAction.valueOf(actionStr.trim().uppercase()) }.getOrNull()
            ?: return ValidationOutcome.Rejected("REJECTED_SCHEMA", "Unsupported classification: $actionStr")

        val dataTs = obj.optLong("data_timestamp_ms")
            ?: return ValidationOutcome.Rejected("REJECTED_SCHEMA", "Missing required field: data_timestamp_ms")
        if (kotlin.math.abs(dataTs - expectedCandleTimestampMs) > maxTimestampDriftMs) {
            return ValidationOutcome.Rejected(
                "REJECTED_STALE",
                "AI response timestamp ($dataTs) is stale or inconsistent with snapshot ($expectedCandleTimestampMs)."
            )
        }

        val riskAssessment = obj.optString("risk_assessment")?.takeIf { it.isNotBlank() }
            ?: return ValidationOutcome.Rejected("REJECTED_SCHEMA", "Missing required field: risk_assessment")
        val explanation = obj.optString("concise_explanation")?.takeIf { it.isNotBlank() }
            ?: return ValidationOutcome.Rejected("REJECTED_SCHEMA", "Missing required field: concise_explanation")

        val supporting = obj.optStringList("supporting_observations")
        val contradictory = obj.optStringList("contradictory_observations")
        val invalidations = obj.optStringList("invalidation_conditions")

        if (supporting.isEmpty() || invalidations.isEmpty()) {
            return ValidationOutcome.Rejected(
                "REJECTED_SCHEMA",
                "AI response must include non-empty supporting_observations and invalidation_conditions."
            )
        }

        val entryLow = obj.optDouble("entry_zone_low")
        val entryHigh = obj.optDouble("entry_zone_high")
        val invalidationLevel = obj.optDouble("invalidation_level")
        val stopLoss = obj.optDouble("illustrative_stop_loss")
        val target = obj.optDouble("illustrative_target")
        val rawConf = obj.optDouble("uncalibrated_confidence")?.coerceIn(0.0, 1.0)

        if (action == HypotheticalAction.BUY || action == HypotheticalAction.SELL) {
            if (entryLow == null || entryHigh == null || stopLoss == null || target == null || invalidationLevel == null) {
                return ValidationOutcome.Rejected(
                    "REJECTED_INCONSISTENT",
                    "Directional $action hypothesis requires entry_zone_low/high, invalidation_level, illustrative_stop_loss, and illustrative_target."
                )
            }
            if (entryLow <= 0.0 || entryHigh < entryLow) {
                return ValidationOutcome.Rejected("REJECTED_INCONSISTENT", "Invalid entry zone bounds: [$entryLow, $entryHigh].")
            }
            // Sanity check price proximity (within +/-20% of reference price so hallucinatedNIFTY index 24000 vs NIFTYBEES 270 is caught!)
            if (referencePrice > 0.0 && (kotlin.math.abs(entryLow - referencePrice) / referencePrice > 0.20)) {
                return ValidationOutcome.Rejected(
                    "REJECTED_INCONSISTENT",
                    "Entry zone ($entryLow) deviates >20% from NIFTYBEES reference price ($referencePrice)."
                )
            }
            if (action == HypotheticalAction.BUY) {
                if (stopLoss >= entryLow || target <= entryHigh) {
                    return ValidationOutcome.Rejected(
                        "REJECTED_INCONSISTENT",
                        "BUY geometry invalid: stopLoss ($stopLoss) must be < entryLow ($entryLow) and target ($target) > entryHigh ($entryHigh)."
                    )
                }
            } else {
                if (stopLoss <= entryHigh || target >= entryLow) {
                    return ValidationOutcome.Rejected(
                        "REJECTED_INCONSISTENT",
                        "SELL geometry invalid: stopLoss ($stopLoss) must be > entryHigh ($entryHigh) and target ($target) < entryLow ($entryLow)."
                    )
                }
            }
        }

        return ValidationOutcome.Valid(
            AiMarketInterpretation(
                marketRegime = regime,
                classification = action,
                entryZoneLow = entryLow,
                entryZoneHigh = entryHigh,
                invalidationLevel = invalidationLevel,
                illustrativeStopLoss = stopLoss,
                illustrativeTarget = target,
                riskAssessment = riskAssessment.take(500),
                supportingObservations = supporting.map { it.take(240) },
                contradictoryObservations = contradictory.map { it.take(240) },
                dataTimestampMs = dataTs,
                invalidationConditions = invalidations.map { it.take(240) },
                conciseExplanation = explanation.take(600),
                rawConfidenceEstimate = rawConf,
                confidenceCalibrated = isConfidenceHistoricallyCalibrated,
                modelUsed = modelUsed,
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                estimatedCostUsd = estimatedCostUsd
            )
        )
    }

    private fun extractJsonBlock(raw: String): String {
        val t = raw.trim()
        val start = t.indexOf('{')
        val end = t.lastIndexOf('}')
        return if (start >= 0 && end > start) t.substring(start, end + 1) else ""
    }

    private fun JsonObject.optString(key: String): String? {
        val el: JsonElement = get(key) ?: return null
        return if (el.isJsonNull || !el.isJsonPrimitive) null else el.asString
    }

    private fun JsonObject.optLong(key: String): Long? {
        val el = get(key) ?: return null
        return if (el.isJsonNull || !el.isJsonPrimitive) null else runCatching { el.asLong }.getOrNull()
    }

    private fun JsonObject.optDouble(key: String): Double? {
        val el = get(key) ?: return null
        return if (el.isJsonNull || !el.isJsonPrimitive) null else runCatching { el.asDouble }.getOrNull()
    }

    private fun JsonObject.optStringList(key: String): List<String> {
        val el = get(key) ?: return emptyList()
        if (!el.isJsonArray) return emptyList()
        return el.asJsonArray.mapNotNull { item ->
            if (item.isJsonPrimitive) item.asString.trim().takeIf { it.isNotEmpty() } else null
        }
    }
}
