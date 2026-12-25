package com.skydive.fold.core.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import android.util.Log
import com.skydive.fold.core.llm.SkydiveHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class VoicePreviewState(
    val isBusy: Boolean = false,
    val isPlaying: Boolean = false,
    val status: String = "",
    val isError: Boolean = false
)

/**
 * Plays a short, real Thai sample using the selected Gemini Live voice over the same
 * BidiGenerateContent WebSocket used by the Live engine. This tests the actual server voice
 * (not the offline Android TTS used for local fallback speech).
 */
class GeminiVoicePreview(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val httpClient: OkHttpClient = SkydiveHttpClient.shared.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(VoicePreviewState())
    val state: StateFlow<VoicePreviewState> = _state.asStateFlow()

    @Volatile private var previewJob: Job? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var playbackToken: Long = 0L

    fun preview(apiKey: String, voiceName: String) {
        stop()
        val key = apiKey.trim()
        val voice = voiceName.trim().ifBlank { "Aoede" }
        if (key.isBlank()) {
            _state.value = VoicePreviewState(status = "กรุณากรอก Gemini API Key ก่อนทดสอบเสียง", isError = true)
            return
        }
        val token = ++playbackToken
        previewJob = scope.launch {
            _state.value = VoicePreviewState(isBusy = true, status = "กำลังขอเสียงทดสอบ '$voice' จาก Gemini Live...")
            var lastError = "เชื่อมต่อเสียงทดสอบไม่สำเร็จ"
            for (model in CANDIDATES) {
                if (token != playbackToken) return@launch
                val result = requestVoiceSample(key, voice, model)
                val bytes = result.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                    if (token != playbackToken) return@launch
                    playPcm(bytes, token, voice)
                    return@launch
                }
                lastError = result.exceptionOrNull()?.message ?: lastError
                Log.w(TAG, "Voice preview $model failed: $lastError")
            }
            if (token == playbackToken) {
                _state.value = VoicePreviewState(
                    status = "ทดสอบเสียงไม่สำเร็จ: ${lastError.take(110)}",
                    isError = true
                )
            }
        }
    }

    fun stop() {
        playbackToken += 1
        previewJob?.cancel()
        previewJob = null
        releaseAudioTrack()
        _state.value = VoicePreviewState()
    }

    private suspend fun requestVoiceSample(
        apiKey: String,
        voiceName: String,
        model: String
    ): Result<ByteArray> {
        val done = CompletableDeferred<Result<ByteArray>>()
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val wsUrl = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$encodedKey"
        val setup = buildJsonObject {
            putJsonObject("setup") {
                put("model", if (model.startsWith("models/")) model else "models/$model")
                putJsonObject("generationConfig") {
                    putJsonArray("responseModalities") { add(JsonPrimitive("AUDIO")) }
                    putJsonObject("speechConfig") {
                        put("languageCode", "th-TH")
                        putJsonObject("voiceConfig") {
                            putJsonObject("prebuiltVoiceConfig") { put("voiceName", voiceName) }
                        }
                    }
                }
                putJsonObject("systemInstruction") {
                    putJsonArray("parts") {
                        add(buildJsonObject {
                            put("text", "คุณคือสกายน้อย ผู้ช่วยเสียงภาษาไทย พูดภาษาไทยชัดเจน สั้น เป็นธรรมชาติ และร่าเริงอบอุ่น")
                        })
                    }
                }
            }
        }
        val sampleRequest = buildJsonObject {
            putJsonObject("clientContent") {
                putJsonArray("turns") {
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            add(buildJsonObject {
                                put("text", "พูดทดสอบเสียงสั้น ๆ เป็นภาษาไทย: สวัสดีค่ะ ฉันชื่อสกายน้อย ยินดีที่ได้รู้จักนะคะ")
                            })
                        }
                    })
                }
                put("turnComplete", true)
            }
        }

        val audio = ByteArrayOutputStream()
        var wsRef: WebSocket? = null
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                wsRef = webSocket
                webSocket.send(setup.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
                if (root.containsKey("setupComplete")) {
                    webSocket.send(sampleRequest.toString())
                    return
                }
                root["error"]?.let { err ->
                    val msg = err.toString().take(160)
                    done.complete(Result.failure(IllegalStateException(msg)))
                    runCatching { webSocket.close(1000, null) }
                    return
                }
                root["serverContent"]?.jsonObject?.let { sc ->
                    if (sc["interrupted"]?.jsonPrimitive?.booleanOrNull == true) {
                        done.complete(Result.failure(IllegalStateException("ถูกขัดจังหวะ")))
                        runCatching { webSocket.close(1000, null) }
                        return
                    }
                    sc["modelTurn"]?.jsonObject?.get("parts")?.jsonArray?.forEach { partEl ->
                        val inline = partEl.jsonObject["inlineData"]?.jsonObject ?: return@forEach
                        val mime = inline["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val b64 = inline["data"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (b64.isNotBlank() && (mime.startsWith("audio", true) || mime.isBlank())) {
                            runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                                ?.takeIf { it.isNotEmpty() }
                                ?.let { audio.write(it) }
                        }
                    }
                    if (sc["turnComplete"]?.jsonPrimitive?.booleanOrNull == true) {
                        val bytes = audio.toByteArray()
                        if (bytes.isNotEmpty()) {
                            done.complete(Result.success(bytes))
                        } else {
                            done.complete(Result.failure(IllegalStateException("ไม่ได้รับข้อมูลเสียงจาก Gemini")))
                        }
                        runCatching { webSocket.close(1000, null) }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(1000, null) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!done.isCompleted) {
                    done.complete(Result.failure(IllegalStateException("เซิร์ฟเวอร์ปิดการเชื่อมต่อ ($code ${reason.take(60)})")))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!done.isCompleted) {
                    val code = response?.code?.let { "HTTP $it · " }.orEmpty()
                    done.complete(Result.failure(IllegalStateException("$code${t.message.orEmpty().take(90)}")))
                }
            }
        }

        val req = Request.Builder().url(wsUrl).build()
        val ws = httpClient.newWebSocket(req, listener)
        wsRef = ws
        return try {
            val result = withTimeoutOrNull(18_000L) { done.await() }
                ?: Result.failure(IllegalStateException("หมดเวลารอเสียงทดสอบ"))
            if (result.isSuccess) Result.success(result.getOrThrow()) else result
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            runCatching { ws.close(1000, null) }
        }
    }

    private fun playPcm(pcm: ByteArray, token: Long, voice: String) {
        val usable = pcm.size - (pcm.size % 2)
        if (usable <= 0) {
            _state.value = VoicePreviewState(status = "ข้อมูลเสียงทดสอบว่างเปล่า", isError = true)
            return
        }
        val minBuf = AudioTrack.getMinBufferSize(
            24000,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4800)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(24000)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, usable))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        }.getOrNull()
        if (track == null) {
            _state.value = VoicePreviewState(status = "เล่นเสียงทดสอบไม่ได้ (AudioTrack ใช้งานไม่ได้)", isError = true)
            return
        }
        releaseAudioTrack()
        audioTrack = track
        val written = runCatching { track.write(pcm, 0, usable) }.getOrDefault(-1)
        if (written <= 0) {
            releaseAudioTrack()
            _state.value = VoicePreviewState(status = "เขียนข้อมูลเสียงทดสอบไม่สำเร็จ", isError = true)
            return
        }
        runCatching { track.play() }
        val durationMs = (usable / 2L * 1000L / 24000L).coerceAtLeast(400L)
        _state.value = VoicePreviewState(
            isPlaying = true,
            status = "กำลังเล่นเสียงทดสอบ '$voice' · ${String.format(java.util.Locale.US, "%.1f", durationMs / 1000f)} วิ"
        )
        scope.launch {
            delay(durationMs + 450L)
            if (token == playbackToken) {
                releaseAudioTrack()
                _state.value = VoicePreviewState(status = "เล่นเสียง '$voice' จบแล้ว — กดเพื่อฟังซ้ำได้")
            }
        }
    }

    private fun releaseAudioTrack() {
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            runCatching { track.stop() }
            runCatching { track.flush() }
            runCatching { track.release() }
        }
    }

    companion object {
        private const val TAG = "GeminiVoicePreview"
        private val CANDIDATES = listOf(
            "gemini-4-live",
            "gemini-live-1",
            "gemini-3.8-live",
            "gemini-2.5-flash-native-audio-preview-12-2025"
        )
    }
}
