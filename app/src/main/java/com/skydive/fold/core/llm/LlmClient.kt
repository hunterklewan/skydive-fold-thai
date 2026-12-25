package com.skydive.fold.core.llm

import com.skydive.fold.core.memory.ExecutionTier
import com.skydive.fold.core.perception.TimedVisualFrame
import com.skydive.fold.core.routing.LlmActionPayload
import kotlinx.serialization.json.Json

data class TokenUsage(
    val inputTokens: Int = 0,
    val cachedInputTokens: Int = 0,
    val outputTokens: Int = 0
)

data class LlmResponse(
    val payload: LlmActionPayload,
    val usage: TokenUsage = TokenUsage(),
    val estimatedCostUsd: Double = 0.0,
    val latencyMs: Long = 0L,
    val tier: ExecutionTier,
    val rawText: String = ""
)

interface LlmClient {
    suspend fun decideNextAction(
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64Jpeg: String? = null,
        recentVisualFrames: List<TimedVisualFrame> = emptyList(),
        onStreamDelta: ((String) -> Unit)? = null
    ): LlmResponse
}

object LlmJsonParser {
    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    /**
     * Robustly extracts and parses the JSON action object even if a local 4B model wraps it
     * in markdown code fences or adds brief commentary.
     */
    fun parseActionPayload(raw: String): LlmActionPayload {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        if (cleaned.isBlank()) {
            return LlmActionPayload(
                thought = "Empty model response",
                action = "error",
                answer = "โมเดลตอบกลับว่างเปล่า"
            )
        }

        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        val candidate = if (start >= 0 && end > start) {
            cleaned.substring(start, end + 1)
        } else {
            cleaned
        }

        return runCatching {
            json.decodeFromString(LlmActionPayload.serializer(), candidate)
        }.getOrElse {
            // If the model attempted JSON (contains '{') but truncated/corrupted it, flag error instead of false "done"
            val looksBrokenJson = cleaned.contains('{')
            LlmActionPayload(
                thought = if (looksBrokenJson) "Malformed JSON response" else "Fallback plain text response",
                action = if (looksBrokenJson) "error" else "done",
                answer = if (looksBrokenJson) "รูปแบบการตอบกลับของโมเดลไม่ครบถ้วน" else cleaned.take(400)
            )
        }
    }

    /**
     * Estimates USD cost based on Dec 2026 published token rates.
     */
    fun estimateCostUsd(modelId: String, usage: TokenUsage, isLocal: Boolean): Double {
        if (isLocal) return 0.0
        val lower = modelId.lowercase()
        val (inPerM, cachedPerM, outPerM) = when {
            lower.contains("gpt-6.1-terra") -> Triple(1.00, 0.05, 5.00)
            lower.contains("glm-5.4") || lower.contains("glm-5") -> Triple(1.40, 0.26, 4.40)
            lower.contains("gemini-3.8-flash") || lower.contains("gemini-3.6-flash") ->
                Triple(0.75, 0.075, 3.75)
            lower.contains("gemini-3.1-flash-lite") -> Triple(0.25, 0.025, 1.50)
            lower.contains("flash-lite") -> Triple(0.30, 0.03, 2.50)
            lower.contains("gemini-4") || lower.contains("pro") -> Triple(4.00, 0.20, 20.00)
            lower.contains("ui-tars") -> Triple(0.10, 0.10, 0.20)
            else -> Triple(1.00, 0.10, 4.00)
        }
        val uncachedIn = (usage.inputTokens - usage.cachedInputTokens).coerceAtLeast(0)
        return (uncachedIn / 1_000_000.0) * inPerM +
            (usage.cachedInputTokens / 1_000_000.0) * cachedPerM +
            (usage.outputTokens / 1_000_000.0) * outPerM
    }
}
