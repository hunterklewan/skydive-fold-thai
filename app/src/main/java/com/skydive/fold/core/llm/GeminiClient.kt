package com.skydive.fold.core.llm

import android.util.Log
import com.skydive.fold.core.memory.ExecutionTier
import com.skydive.fold.core.perception.TimedVisualFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Fast, resilient Google Gemini REST API client:
 * - Snappy 18s per-attempt timeout so an overloaded endpoint never hangs for 60s
 * - Automatic cascade across fast vision-capable Gemini models on 503/429/404/timeout
 * - Remembers the fastest healthy model in memory for 5 minutes so Steps 2..N run in ~1-2s!
 * - Uses proper thinkingConfig (thinkingBudget=256 for 2.5, thinkingLevel=LOW for 3.x) + 4096 maxOutputTokens
 */
class GeminiClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val modelId: String,
    private val tier: ExecutionTier = ExecutionTier.CLOUD_FRONTIER,
    private val deepThinking: Boolean = false
) : LlmClient {

    private val httpClient: OkHttpClient = SkydiveHttpClient.shared.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(if (deepThinking) 28 else 16, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    override suspend fun decideNextAction(
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64Jpeg: String?,
        recentVisualFrames: List<TimedVisualFrame>,
        onStreamDelta: ((String) -> Unit)?
    ): LlmResponse = withContext(Dispatchers.IO) {
        val rawRequested = modelId.trim().removePrefix("models/")
        val requested = if (rawRequested.isBlank() || com.skydive.fold.core.config.isRetiredGeminiModel(rawRequested)) {
            if (deepThinking) "gemini-3.8-flash" else "gemini-3.5-flash-lite"
        } else {
            rawRequested
        }
        val cacheKey = "${requested.lowercase()}|deep=$deepThinking"
        val sticky = getStickyHealthyModel(cacheKey)
        val candidates = buildList {
            if (sticky != null && !isKnownDead404(sticky)) add(sticky)
            if (requested !in this && !isKnownDead404(requested)) add(requested)
            val defaults = if (deepThinking) {
                listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
            } else {
                listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-3.6-flash", "gemini-3.8-flash")
            }
            defaults.forEach { m ->
                if (m !in this && !isKnownDead404(m)) add(m)
            }
            // Safety net: if negative cache cleared everything, still attempt defaults fresh
            if (isEmpty()) addAll(defaults)
        }

        var lastError: Exception? = null
        // Tight cascade budget: fast steps fail over to GLM/backup within 24s; deep System-2 within 38s
        val cascadeDeadlineMs = System.currentTimeMillis() + (if (deepThinking) 38_000L else 24_000L)
        for ((idx, candidateModel) in candidates.withIndex()) {
            if (idx > 0 && System.currentTimeMillis() >= cascadeDeadlineMs) {
                Log.w(TAG, "Gemini cascade budget reached; handing off to fallback provider")
                break
            }
            try {
                val res = callSingleModel(candidateModel, systemPrompt, userPrompt, screenshotBase64Jpeg, recentVisualFrames)
                rememberHealthyModel(cacheKey, candidateModel)
                return@withContext res
            } catch (e: RetryableGeminiException) {
                Log.w(TAG, "Model $candidateModel failed (${e.reason}), cascading (${idx + 1}/${candidates.size})")
                if (e.reason == "HTTP 404") markDead404(candidateModel)
                if (candidateModel == sticky) clearStickyModel(cacheKey)
                lastError = e
            } catch (e: SocketTimeoutException) {
                Log.w(TAG, "Model $candidateModel timed out, cascading (${idx + 1}/${candidates.size})")
                if (candidateModel == sticky) clearStickyModel(cacheKey)
                lastError = IOException("Timeout ($candidateModel)")
            }
        }
        throw (lastError ?: IOException("โมเดล Gemini ทุกตัวเต็มหรือหมดเวลารอ กรุณาลองใหม่อีกครั้ง"))
    }

    private class RetryableGeminiException(val reason: String, message: String) : IOException(message)

    private suspend fun callSingleModel(
        cleanModel: String,
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64Jpeg: String?,
        recentVisualFrames: List<TimedVisualFrame> = emptyList(),
        omitThinkingConfig: Boolean = false
    ): LlmResponse {
        val started = System.currentTimeMillis()
        // Security: pass Gemini API key in HTTP header instead of URL query string (prevents URL/log leaks)
        val endpoint = "${baseUrl.trimEnd('/')}/models/$cleanModel:generateContent"

        val parts = buildJsonArray {
            add(buildJsonObject { put("text", userPrompt) })
            val nowMs = System.currentTimeMillis()
            recentVisualFrames.takeLast(3).forEachIndexed { idx, frame ->
                if (frame.jpegBase64.isNotBlank()) {
                    val agoSec = "%.1f".format(((nowMs - frame.timestampMs).coerceAtLeast(0L)) / 1000.0)
                    add(buildJsonObject { put("text", "[VISUAL HISTORY FRAME #${idx + 1} (-${agoSec}s, ${frame.regionHint})]:") })
                    add(
                        buildJsonObject {
                            put(
                                "inlineData",
                                buildJsonObject {
                                    put("mimeType", "image/jpeg")
                                    put("data", frame.jpegBase64)
                                }
                            )
                        }
                    )
                }
            }
            if (!screenshotBase64Jpeg.isNullOrBlank()) {
                if (recentVisualFrames.isNotEmpty()) {
                    add(buildJsonObject { put("text", "[CURRENT LIVE SCREEN NOW (0.0s)]:") })
                }
                add(
                    buildJsonObject {
                        put(
                            "inlineData",
                            buildJsonObject {
                                put("mimeType", "image/jpeg")
                                put("data", screenshotBase64Jpeg)
                            }
                        )
                    }
                )
            }
        }

        val lowerModel = cleanModel.lowercase()
        val isLiteModel = lowerModel.contains("lite")
        val generationConfig = buildJsonObject {
            put("temperature", 0.2)
            put("maxOutputTokens", 4096)
            put("responseMimeType", "application/json")
            if (!omitThinkingConfig) {
                when {
                    (lowerModel.startsWith("gemini-3") || lowerModel.startsWith("gemini-4")) &&
                        (!isLiteModel || deepThinking) -> {
                        put(
                            "thinkingConfig",
                            buildJsonObject {
                                put("thinkingLevel", if (deepThinking) "HIGH" else "LOW")
                                put("includeThoughts", false)
                            }
                        )
                    }
                    lowerModel.startsWith("gemini-2.5") -> {
                        put(
                            "thinkingConfig",
                            buildJsonObject {
                                put("thinkingBudget", if (deepThinking) 3072 else 512)
                                put("includeThoughts", false)
                            }
                        )
                    }
                }
            }
        }

        val bodyJson = buildJsonObject {
            put(
                "systemInstruction",
                buildJsonObject {
                    put("parts", buildJsonArray { add(buildJsonObject { put("text", systemPrompt) }) })
                }
            )
            put(
                "contents",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("parts", parts)
                        }
                    )
                }
            )
            put("generationConfig", generationConfig)
        }

        Log.d(TAG, "Calling Gemini model=$cleanModel img=${screenshotBase64Jpeg?.length ?: 0}B")

        val request = Request.Builder()
            .url(endpoint)
            .header("x-goog-api-key", apiKey)
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        httpClient.newCall(request).awaitResponse().use { resp ->
            val rawBody = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                Log.e(TAG, "Gemini HTTP ${resp.code} ($cleanModel): ${rawBody.take(300)}")
                if (resp.code == 400 && !omitThinkingConfig && rawBody.contains("thinking", ignoreCase = true)) {
                    Log.w(TAG, "Model $cleanModel rejected thinkingConfig; retrying cleanly without thinkingConfig")
                    return callSingleModel(
                        cleanModel = cleanModel,
                        systemPrompt = systemPrompt,
                        userPrompt = userPrompt,
                        screenshotBase64Jpeg = screenshotBase64Jpeg,
                        omitThinkingConfig = true
                    )
                }
                val readable = "Gemini API ${resp.code} ($cleanModel): ${extractReadableError(rawBody)}"
                if (resp.code == 503 || resp.code == 429 || resp.code == 404 || resp.code >= 500) {
                    throw RetryableGeminiException("HTTP ${resp.code}", readable)
                }
                throw IOException(readable)
            }

            val root = LlmJsonParser.json.parseToJsonElement(rawBody).jsonObject
            val candidateObj = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
            val finishReason = candidateObj?.get("finishReason")?.jsonPrimitive?.contentOrNull.orEmpty()
            val respParts = candidateObj?.get("content")?.jsonObject?.get("parts")?.jsonArray

            val nonThoughtText = respParts
                ?.mapNotNull { el ->
                    val obj = el.jsonObject
                    val isThought = obj["thought"]?.jsonPrimitive?.booleanOrNull == true
                    if (isThought) null else obj["text"]?.jsonPrimitive?.contentOrNull
                }
                ?.joinToString("\n")
                ?.trim()
                .orEmpty()

            val fallbackText = if (nonThoughtText.isNotBlank()) {
                nonThoughtText
            } else {
                respParts?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    ?.joinToString("\n")
                    ?.trim()
                    .orEmpty()
            }

            if (fallbackText.isBlank()) {
                val reason = finishReason.ifBlank { "EMPTY" }
                throw IOException("Gemini ($cleanModel) mengembalikan respons kosong ($reason)")
            }

            val meta = root["usageMetadata"] as? JsonObject
            val inTokens = meta?.get("promptTokenCount")?.jsonPrimitive?.intOrNull ?: 0
            val cachedTokens = meta?.get("cachedContentTokenCount")?.jsonPrimitive?.intOrNull ?: 0
            val outTokens = meta?.get("candidatesTokenCount")?.jsonPrimitive?.intOrNull ?: 0

            val usage = TokenUsage(inTokens, cachedTokens, outTokens)
            val latency = System.currentTimeMillis() - started
            Log.d(TAG, "Gemini OK ($cleanModel) in ${latency}ms out=${outTokens}tok text=${fallbackText.take(180)}")

            val payload = LlmJsonParser.parseActionPayload(fallbackText)

            return LlmResponse(
                payload = payload,
                usage = usage,
                estimatedCostUsd = LlmJsonParser.estimateCostUsd(cleanModel, usage, isLocal = false),
                latencyMs = latency,
                tier = tier,
                rawText = fallbackText
            )
        }
    }

    suspend fun testConnection(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        try {
            decideNextAction(
                systemPrompt = "Return valid JSON only: {\"action\":\"done\",\"answer\":\"OK\"}",
                userPrompt = "Ping",
                screenshotBase64Jpeg = null
            )
            val ms = System.currentTimeMillis() - started
            val cacheKey = "${modelId.trim().removePrefix("models/").lowercase()}|deep=$deepThinking"
            val active = getStickyHealthyModel(cacheKey) ?: modelId
            true to "เชื่อมต่อแล้ว ($active · ${ms} ms)"
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            false to (e.message ?: "เชื่อมต่อ Gemini ไม่สำเร็จ")
        }
    }

    private fun extractReadableError(raw: String): String {
        return runCatching {
            val obj = LlmJsonParser.json.parseToJsonElement(raw).jsonObject
            obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull ?: raw.take(180)
        }.getOrDefault(raw.take(180))
    }

    companion object {
        private const val TAG = "SkydiveGemini"
        // Scoped per (requestedModel, deepThinking) so low-cost Auto-Summarizer NEVER downgrades System-2 Deep Brain!
        private val stickyModelsByScope = ConcurrentHashMap<String, Pair<String, Long>>()
        // 30-min negative cache so retired 404 models are skipped in 0ms
        private val deadModels404 = ConcurrentHashMap<String, Long>()

        private fun isKnownDead404(model: String): Boolean {
            val ts = deadModels404[model.lowercase()] ?: return false
            return System.currentTimeMillis() - ts < 1_800_000L
        }

        private fun markDead404(model: String) {
            deadModels404[model.lowercase()] = System.currentTimeMillis()
        }

        private fun getStickyHealthyModel(scopeKey: String): String? {
            val (m, ts) = stickyModelsByScope[scopeKey] ?: return null
            return if (System.currentTimeMillis() - ts < 300_000L) m else null
        }

        private fun rememberHealthyModel(scopeKey: String, model: String) {
            stickyModelsByScope[scopeKey] = model to System.currentTimeMillis()
        }

        private fun clearStickyModel(scopeKey: String) {
            stickyModelsByScope.remove(scopeKey)
        }
    }
}
