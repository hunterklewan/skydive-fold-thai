package com.skydive.fold.core.live

import android.content.Context
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.skydive.fold.core.config.AgentConfig
import com.skydive.fold.core.llm.SkydiveHttpClient
import com.skydive.fold.core.llm.awaitResponse
import com.skydive.fold.core.perception.SetOfMarkRenderer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Native single-connection WebRTC transport for Google Gemini Live Interactions API (`/v1beta/interactions` + `:webrtc`).
 *
 * Streams in 1 UDP WebRTC session:
 * - Full-duplex Opus audio with Android hardware AEC + Noise Suppression (`JavaAudioDeviceModule`)
 * - Real-time orientation-safe screen video RTP track (1–2 FPS, capped 640px long edge)
 * - Structured JSON `"events"` RTCDataChannel (live transcripts + async `function_call` / `function_result`)
 *
 * If Google's `/v1beta/interactions:webrtc` endpoint isn't enabled on the user's API key (e.g. Free Tier 403/404),
 * returns `ConnectOutcome.FallbackToWebSocket(reason)` fast (<1.5s) so `GeminiLiveEngine` falls back cleanly
 * to its single-connection Bidi WebSocket with zero user disruption.
 */
class GeminiWebRtcTransport(
    private val context: Context,
    private val callbacks: Callbacks
) : AutoCloseable {

    interface Callbacks {
        fun onConnected(model: String)
        fun onUserTranscript(text: String, isFinal: Boolean, transcriptId: String = "")
        fun onAiTranscript(text: String, isFinal: Boolean)
        fun onAiSpeakingState(speaking: Boolean)
        fun onFunctionCall(callId: String, name: String, args: JsonObject)
        fun onDisconnected(reason: String, isError: Boolean)
        suspend fun captureVideoBitmap(): Bitmap?
    }

    sealed interface ConnectOutcome {
        data class Connected(val model: String, val interactionId: String) : ConnectOutcome
        data class FallbackToWebSocket(val reason: String) : ConnectOutcome
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val workerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Skydive-WebRTC").apply { isDaemon = true }
    }
    private val workerDispatcher = workerExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(workerDispatcher + SupervisorJob())
    private val frameScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var micTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var screenTrack: VideoTrack? = null
    private var videoPushJob: Job? = null

    @Volatile
    private var eventsChannel: DataChannel? = null

    @Volatile
    private var closed = false

    @Volatile
    private var hasConnectedOnce = false

    private data class PendingFunctionStep(
        val callId: String,
        val name: String,
        val initialArgs: JsonObject?,
        val partialArgs: StringBuilder = StringBuilder()
    )

    private val transcriptSources = ConcurrentHashMap<String, String>()
    private val pendingFunctionSteps = ConcurrentHashMap<Int, PendingFunctionStep>()
    private val dispatchedCallIds = ConcurrentHashMap.newKeySet<String>()
    private val videoPushMutex = Mutex()
    @Volatile
    private var pushedFrameCount = 0

    @Volatile
    private var activeModel: String = ""

    @Volatile
    private var audioModeOwned = false

    @Volatile
    private var savedAudioMode = AudioManager.MODE_NORMAL

    private val httpClient = SkydiveHttpClient.shared.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    suspend fun connect(
        apiKey: String,
        systemInstruction: String,
        functionDeclarations: JsonArray,
        voiceName: String,
        enableMic: Boolean
    ): ConnectOutcome = withContext(workerDispatcher) {
        if (closed) return@withContext ConnectOutcome.FallbackToWebSocket("Transport closed")

        var lastFailureReason = "WebRTC unavailable"
        for (model in CANDIDATE_WEBRTC_MODELS) {
            if (closed) return@withContext ConnectOutcome.FallbackToWebSocket("Cancelled")
            val attempt = tryConnectModel(
                apiKey = apiKey,
                model = model,
                systemInstruction = systemInstruction,
                functionDeclarations = functionDeclarations,
                voiceName = voiceName,
                enableMic = enableMic
            )
            when (attempt) {
                is ConnectOutcome.Connected -> return@withContext attempt
                is ConnectOutcome.FallbackToWebSocket -> {
                    lastFailureReason = attempt.reason
                    Log.w(TAG, "WebRTC attempt ($model) fell back: ${attempt.reason}")
                    disposePeerOnly()
                }
            }
        }
        ConnectOutcome.FallbackToWebSocket(lastFailureReason)
    }

    private suspend fun tryConnectModel(
        apiKey: String,
        model: String,
        systemInstruction: String,
        functionDeclarations: JsonArray,
        voiceName: String,
        enableMic: Boolean
    ): ConnectOutcome {
        // 1. Create Live Interaction via POST /v1beta/interactions (flat Interactions API tool format: {"type":"function", ...})
        // Skip optional speech_config that v1beta rejects on duplex models so first POST returns HTTP 200 immediately!
        val flatTools = convertToInteractionsTools(functionDeclarations)
        val createBody = buildJsonObject {
            put("model", model)
            put("store", false)
            put("system_instruction", systemInstruction)
            put("tools", flatTools)
        }.toString()

        val createResp = postCreateInteraction(apiKey, createBody)

        if (createResp.first !in 200..299) {
            return ConnectOutcome.FallbackToWebSocket(
                "interactions HTTP ${createResp.first}: ${createResp.second.take(140)}"
            )
        }
        Log.i(TAG, "POST /interactions ($model) OK: ${createResp.second.take(280)}")

        val createJson = runCatching { json.parseToJsonElement(createResp.second).jsonObject }.getOrNull()
            ?: return ConnectOutcome.FallbackToWebSocket("Invalid interactions JSON")
        val rawId = createJson["id"]?.jsonPrimitive?.contentOrNull
            ?: createJson["name"]?.jsonPrimitive?.contentOrNull
            ?: return ConnectOutcome.FallbackToWebSocket("Missing interaction id")
        val normalizedPath = if (rawId.startsWith("interactions/")) rawId else "interactions/$rawId"

        // 2. Mint scoped ephemeral auth_token (falls back cleanly to apiKey if direct auth works)
        val authTokenReq = Request.Builder()
            .url("${AgentConfig.GEMINI_BASE_URL}/$normalizedPath/auth_tokens")
            .header("x-goog-api-key", apiKey)
            .post("{}".toRequestBody(JSON_MEDIA))
            .build()

        val ephemeralToken = runCatching {
            withContext(Dispatchers.IO) {
                httpClient.newCall(authTokenReq).awaitResponse().use { r ->
                    if (r.isSuccessful) {
                        val body = r.body?.string().orEmpty()
                        val obj = json.parseToJsonElement(body).jsonObject
                        obj["auth_token"]?.jsonPrimitive?.contentOrNull
                            ?: obj["token"]?.jsonPrimitive?.contentOrNull
                            ?: obj["name"]?.jsonPrimitive?.contentOrNull
                    } else null
                }
            }
        }.getOrNull().orEmpty().ifBlank { apiKey }

        if (closed) return ConnectOutcome.FallbackToWebSocket("Closed before WebRTC setup")

        // 3. Initialize Android WebRTC PeerConnection with hardware AEC/NS Opus audio + Screen video track + "events" DataChannel
        try {
            ensureWebRtcInitialized(context)
            if (enableMic) {
                activateCommunicationAudioMode()
            }
            val egl = EglBase.create().also { eglBase = it }
            val adm = if (enableMic) {
                val voiceAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                JavaAudioDeviceModule.builder(context.applicationContext)
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioAttributes(voiceAttrs)
                    .setUseHardwareAcousticEchoCanceler(true)
                    .setUseHardwareNoiseSuppressor(true)
                    .createAudioDeviceModule()
            } else null

            val f = try {
                PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                    .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                    .apply { if (adm != null) setAudioDeviceModule(adm) }
                    .createPeerConnectionFactory()
            } finally {
                adm?.release()
            }
            factory = f

            val iceGathered = CompletableDeferred<Unit>()
            val iceServers = listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
            )
            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }

            val peer = f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                    if (state == PeerConnection.IceGatheringState.COMPLETE) {
                        iceGathered.complete(Unit)
                    }
                }

                override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                    Log.d(TAG, "WebRTC PeerConnectionState -> $newState")
                    when (newState) {
                        PeerConnection.PeerConnectionState.CONNECTED -> {
                            hasConnectedOnce = true
                            activeModel = model
                            Log.i(TAG, "WebRTC CONNECTED (dc=${eventsChannel?.label()}:${eventsChannel?.state()})")
                            callbacks.onConnected(model)
                            startScreenVideoPushLoop()
                        }
                        PeerConnection.PeerConnectionState.FAILED -> {
                            if (hasConnectedOnce && !closed) callbacks.onDisconnected("การเชื่อมต่อ WebRTC หลุด", true)
                        }
                        PeerConnection.PeerConnectionState.DISCONNECTED,
                        PeerConnection.PeerConnectionState.CLOSED -> {
                            if (hasConnectedOnce && !closed) callbacks.onDisconnected("ปิดเซสชัน WebRTC แล้ว", false)
                        }
                        else -> Unit
                    }
                }

                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceCandidate(candidate: IceCandidate) {}
                override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
                override fun onSignalingChange(state: PeerConnection.SignalingState) {}
                override fun onAddStream(stream: MediaStream) {}
                override fun onRemoveStream(stream: MediaStream) {}
                override fun onRenegotiationNeeded() {}
                override fun onDataChannel(dc: DataChannel) {
                    Log.i(TAG, "Server opened DataChannel label=${dc.label()} state=${dc.state()}")
                    if (dc.label() == "events" || eventsChannel == null || eventsChannel?.state() != DataChannel.State.OPEN) {
                        attachEventsChannel(dc)
                    }
                }
            }) ?: return ConnectOutcome.FallbackToWebSocket("createPeerConnection returned null")
            peerConnection = peer

            // Audio transceiver (Opus duplex with HW AEC & NS)
            if (enableMic) {
                val aConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                }
                val aSrc = f.createAudioSource(aConstraints).also { audioSource = it }
                val aTrack = f.createAudioTrack("skydive_mic", aSrc).also {
                    it.setEnabled(true)
                    micTrack = it
                }
                peer.addTransceiver(
                    aTrack,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
                )
            } else {
                peer.addTransceiver(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
                )
            }

            // Video transceiver (Live Screen Stream 1-2 FPS)
            val vSrc = f.createVideoSource(true).also { videoSource = it }
            val vTrack = f.createVideoTrack("skydive_screen", vSrc).also {
                it.setEnabled(true)
                screenTrack = it
            }
            val sender = peer.addTransceiver(
                vTrack,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
            ).sender
            runCatching {
                val p = sender.parameters
                p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                p.encodings.forEach { it.maxBitrateBps = 1_800_000 }
                sender.setParameters(p)
            }

            // Events DataChannel (ordered, reliable JSON events)
            val dc = peer.createDataChannel("events", DataChannel.Init().apply {
                ordered = true
            })
            attachEventsChannel(dc)

            // Create SDP Offer + gather ICE
            val offer = awaitSdp { peer.createOffer(it, MediaConstraints()) }
                ?: return ConnectOutcome.FallbackToWebSocket("createOffer returned null")
            awaitSdp { peer.setLocalDescription(it, offer) }
            withTimeoutOrNull(3_500L) { iceGathered.await() }
            val localSdp = peer.localDescription?.description
                ?: return ConnectOutcome.FallbackToWebSocket("Missing local SDP")

            // 4. Exchange SDP via POST /v1beta/interactions/{id}:webrtc
            val answerSdp = exchangeSdpWithGoogle(normalizedPath, ephemeralToken, localSdp)
                ?: return ConnectOutcome.FallbackToWebSocket("SDP :webrtc handshake failed")

            val mLines = answerSdp.lineSequence().filter { it.startsWith("m=") }.joinToString(" | ")
            Log.i(TAG, "WebRTC answer SDP media lines: $mLines")

            awaitSdp {
                peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
            }

            Log.i(TAG, "WebRTC SDP answer applied for $model ($normalizedPath)!")
            return ConnectOutcome.Connected(model, rawId)
        } catch (t: Throwable) {
            return ConnectOutcome.FallbackToWebSocket("WebRTC setup exception: ${t.message}")
        }
    }

    private suspend fun postCreateInteraction(apiKey: String, body: String): Pair<Int, String> {
        val req = Request.Builder()
            .url("${AgentConfig.GEMINI_BASE_URL}/interactions")
            .header("x-goog-api-key", apiKey)
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        return runCatching {
            withContext(Dispatchers.IO) {
                httpClient.newCall(req).awaitResponse().use { r ->
                    r.code to (r.body?.string().orEmpty())
                }
            }
        }.getOrElse { e ->
            -1 to "interactions create network error: ${e.message}"
        }
    }

    /**
     * Converts Gemini Bidi `functionDeclarations` (UPPERCASE schema types) into Google Interactions API
     * flat `tools` array (`{"type":"function","name":...,"description":...,"parameters":{"type":"object",...}}`).
     */
    private fun convertToInteractionsTools(decls: JsonArray): JsonArray = buildJsonArray {
        for (el in decls) {
            val obj = el.jsonObject
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: continue
            val desc = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val params = obj["parameters"]?.jsonObject
            add(
                buildJsonObject {
                    put("type", "function")
                    put("name", name)
                    if (desc.isNotBlank()) put("description", desc)
                    if (params != null) {
                        put("parameters", normalizeJsonSchemaTypes(params))
                    } else {
                        putJsonObject("parameters") {
                            put("type", "object")
                            putJsonObject("properties") {}
                        }
                    }
                }
            )
        }
    }

    private fun normalizeJsonSchemaTypes(obj: JsonObject): JsonObject = buildJsonObject {
        for ((k, v) in obj) {
            when {
                k == "type" && v is JsonPrimitive -> put(k, v.content.lowercase())
                v is JsonObject -> put(k, normalizeJsonSchemaTypes(v))
                else -> put(k, v)
            }
        }
    }

    private suspend fun exchangeSdpWithGoogle(
        normalizedPath: String,
        tokenOrKey: String,
        offerSdp: String
    ): String? = withContext(Dispatchers.IO) {
        val url = "${AgentConfig.GEMINI_BASE_URL}/$normalizedPath:webrtc"
        // Google Live Interactions API v1beta expects {"offer_sdp": "..."} and returns {"answer_sdp": "..."}!
        val primaryPayload = buildJsonObject { put("offer_sdp", offerSdp) }.toString()
        val reqPrimary = Request.Builder()
            .url(url)
            .header("x-goog-api-key", tokenOrKey)
            .post(primaryPayload.toRequestBody(JSON_MEDIA))
            .build()

        val first = runCatching {
            httpClient.newCall(reqPrimary).awaitResponse().use { r -> r.code to r.body?.string().orEmpty() }
        }.getOrNull()

        if (first != null && first.first in 200..299) {
            return@withContext extractAnswerSdp(first.second)
        }
        Log.w(TAG, ":webrtc offer_sdp failed code=${first?.first} body=${first?.second?.take(180)}")

        // Secondary fallback in case server variant expects {"sdp": "..."}
        val fallbackPayload = buildJsonObject { put("sdp", offerSdp) }.toString()
        val reqFallback = Request.Builder()
            .url(url)
            .header("x-goog-api-key", tokenOrKey)
            .post(fallbackPayload.toRequestBody(JSON_MEDIA))
            .build()
        val second = runCatching {
            httpClient.newCall(reqFallback).awaitResponse().use { r -> r.code to r.body?.string().orEmpty() }
        }.getOrNull()
        if (second != null && second.first in 200..299) {
            return@withContext extractAnswerSdp(second.second)
        }
        Log.w(TAG, ":webrtc sdp fallback failed code=${second?.first} body=${second?.second?.take(180)}")
        null
    }

    private fun extractAnswerSdp(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.startsWith("v=0")) return trimmed
        val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
        return obj["answer_sdp"]?.jsonPrimitive?.contentOrNull
            ?: obj["sdp"]?.jsonPrimitive?.contentOrNull
            ?: obj["answer"]?.jsonPrimitive?.contentOrNull
            ?: obj["answer"]?.jsonObject?.get("sdp")?.jsonPrimitive?.contentOrNull
    }

    private fun attachEventsChannel(dc: DataChannel) {
        eventsChannel?.unregisterObserver()
        eventsChannel = dc
        Log.i(TAG, "Attached DataChannel label=${dc.label()} initialState=${dc.state()}")
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                Log.i(TAG, "WebRTC DataChannel[${dc.label()}] state=${dc.state()}")
                if (dc.state() == DataChannel.State.CLOSED && hasConnectedOnce && !closed) {
                    callbacks.onDisconnected("DataChannel ditutup", false)
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                if (closed) return
                val dup = buffer.data.slice()
                val bytes = ByteArray(dup.remaining())
                dup.get(bytes)
                val text = bytes.toString(Charsets.UTF_8)
                handleDataChannelEvent(text)
            }
        })
    }

    private fun handleDataChannelEvent(raw: String) {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        val eventType = obj["event_type"]?.jsonPrimitive?.contentOrNull
            ?: obj["type"]?.jsonPrimitive?.contentOrNull
            ?: ""
        if (eventType != "output.audio.append") {
            Log.d(TAG, "WebRTC DC recv [$eventType]: ${raw.take(220)}")
        }

        when (eventType) {
            "output.transcript.start" -> {
                val trId = obj["transcript_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val source = obj["source"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (trId.isNotBlank() && source.isNotBlank()) {
                    transcriptSources[trId] = source
                }
                if (source == "model") {
                    callbacks.onAiSpeakingState(true)
                }
            }

            "output.transcript.delta", "output.transcript", "output.transcript.stop" -> {
                val trId = obj["transcript_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val txt = obj["delta"]?.jsonPrimitive?.contentOrNull
                    ?: obj["text"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                val source = obj["source"]?.jsonPrimitive?.contentOrNull
                    ?: transcriptSources[trId].orEmpty()
                val isFinal = eventType != "output.transcript.delta" ||
                    obj["transcription_type"]?.jsonPrimitive?.contentOrNull == "final"
                if (txt.isNotBlank()) {
                    if (source == "user") {
                        callbacks.onUserTranscript(txt, isFinal, trId)
                    } else {
                        callbacks.onAiSpeakingState(!isFinal)
                        callbacks.onAiTranscript(txt, isFinal)
                    }
                }
                if (eventType == "output.transcript.stop") {
                    if (trId.isNotBlank()) transcriptSources.remove(trId)
                    if (source != "user") callbacks.onAiSpeakingState(false)
                }
            }

            "input.transcript.delta", "input.transcript" -> {
                val trId = obj["transcript_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val txt = obj["delta"]?.jsonPrimitive?.contentOrNull
                    ?: obj["text"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                val isFinal = eventType == "input.transcript" ||
                    obj["transcription_type"]?.jsonPrimitive?.contentOrNull == "final"
                if (txt.isNotBlank()) {
                    callbacks.onUserTranscript(txt, isFinal, trId)
                }
            }

            "step.start" -> {
                val idx = obj["index"]?.jsonPrimitive?.intOrNull ?: -1
                val step = obj["step"]?.jsonObject
                if (step != null) {
                    val stepType = step["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val nestedCall = step["function_call"]?.jsonObject
                    if (stepType == "function_call" || nestedCall != null) {
                        val fc = nestedCall ?: step
                        val callId = fc["call_id"]?.jsonPrimitive?.contentOrNull
                            ?: fc["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val name = fc["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val initArgs = fc["arguments"]?.jsonObject ?: fc["args"]?.jsonObject
                        if (name.isNotBlank()) {
                            if (idx >= 0) {
                                pendingFunctionSteps[idx] = PendingFunctionStep(callId, name, initArgs)
                            } else {
                                dispatchFunctionCallFields(callId, name, initArgs ?: JsonObject(emptyMap()))
                            }
                        }
                    }
                }
            }

            "step.delta" -> {
                val idx = obj["index"]?.jsonPrimitive?.intOrNull ?: -1
                val delta = obj["delta"]?.jsonObject ?: obj
                val deltaType = delta["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                when (deltaType) {
                    "arguments", "function_call_arguments" -> {
                        val chunk = delta["partial_arguments"]?.jsonPrimitive?.contentOrNull
                            ?: delta["arguments"]?.jsonPrimitive?.contentOrNull
                            ?: delta["delta"]?.jsonPrimitive?.contentOrNull
                            ?: ""
                        if (chunk.isNotEmpty() && idx >= 0) {
                            pendingFunctionSteps[idx]?.partialArgs?.append(chunk)
                        }
                    }
                    "function_call" -> {
                        dispatchFunctionCall(delta)
                    }
                }
            }

            "step.stop" -> {
                val idx = obj["index"]?.jsonPrimitive?.intOrNull ?: -1
                val pending = if (idx >= 0) pendingFunctionSteps.remove(idx) else null
                if (pending != null) {
                    val parsedArgs = pending.partialArgs.toString().trim().takeIf { it.isNotEmpty() }?.let { rawArgs ->
                        runCatching { json.parseToJsonElement(rawArgs).jsonObject }.getOrNull()
                    } ?: pending.initialArgs ?: JsonObject(emptyMap())
                    dispatchFunctionCallFields(pending.callId, pending.name, parsedArgs)
                }
            }

            "content.delta" -> {
                val delta = obj["delta"]?.jsonObject ?: obj
                val deltaType = delta["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (deltaType == "function_call") {
                    dispatchFunctionCall(delta)
                } else {
                    val txt = delta["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (txt.isNotBlank()) {
                        callbacks.onAiSpeakingState(true)
                        callbacks.onAiTranscript(txt, false)
                    }
                }
            }

            "function_call", "tool_call", "output.function_call" -> {
                dispatchFunctionCall(obj)
            }

            "output.interrupted" -> {
                callbacks.onAiSpeakingState(false)
            }

            "interaction.status_update" -> {
                val status = obj["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (status == "completed" || status == "listening" || status == "idle") {
                    callbacks.onAiSpeakingState(false)
                }
            }

            "interaction.completed", "interaction.cancelled" -> {
                callbacks.onAiSpeakingState(false)
            }

            "error" -> {
                val msg = obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: obj["message"]?.jsonPrimitive?.contentOrNull
                    ?: "WebRTC event error"
                Log.w(TAG, "WebRTC server event error: $msg")
            }
        }
    }

    private fun dispatchFunctionCall(obj: JsonObject) {
        val callId = obj["call_id"]?.jsonPrimitive?.contentOrNull
            ?: obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val args = obj["arguments"]?.jsonObject
            ?: obj["args"]?.jsonObject
            ?: JsonObject(emptyMap())
        dispatchFunctionCallFields(callId, name, args)
    }

    private fun dispatchFunctionCallFields(callId: String, name: String, args: JsonObject) {
        if (name.isBlank()) return
        if (callId.isNotBlank() && !dispatchedCallIds.add(callId)) return
        Log.i(TAG, "WebRTC function_call: $name($args) callId=$callId")
        callbacks.onFunctionCall(callId, name, args)
    }

    fun sendFunctionResult(callId: String, name: String, resultText: String, isError: Boolean = false) {
        Log.i(TAG, "WebRTC DC send function_result name=$name callId=$callId dcState=${eventsChannel?.state()}")
        val payload = buildJsonObject {
            put("event_type", "function_result")
            if (callId.isNotBlank()) put("call_id", callId)
            put("name", name)
            put("is_error", isError)
            putJsonObject("result") {
                put("result", resultText)
            }
        }.toString()
        sendDataChannelJson(payload)
    }

    fun sendUserText(text: String) {
        val payload = buildJsonObject {
            put("event_type", "input")
            put(
                "content",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", text)
                        }
                    )
                }
            )
        }.toString()
        sendDataChannelJson(payload)
    }

    fun setMicMuted(muted: Boolean) {
        scope.launch {
            runCatching { micTrack?.setEnabled(!muted) }
        }
    }

    private fun sendDataChannelJson(payload: String) {
        if (closed) return
        scope.launch {
            var waitedMs = 0L
            while (!closed && waitedMs < 2_500L) {
                val dc = eventsChannel
                if (dc != null && dc.state() == DataChannel.State.OPEN) {
                    runCatching {
                        val bytes = payload.toByteArray(Charsets.UTF_8)
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                    }.onFailure { e ->
                        Log.w(TAG, "DataChannel send failed: ${e.message}")
                    }
                    return@launch
                }
                delay(35L)
                waitedMs += 35L
            }
            Log.w(TAG, "DataChannel send skipped after timeout (state=${eventsChannel?.state()})")
        }
    }

    /**
     * Pushes a fresh post-action screen frame onto the WebRTC video track immediately BEFORE sending
     * `function_result`, so Gemini never judges an action from a stale 1s-old video frame!
     */
    suspend fun pushImmediateScreenFrame() {
        if (closed || videoSource == null) return
        withContext(Dispatchers.Default) {
            pushSingleVideoFrameLocked()
        }
    }

    private fun startScreenVideoPushLoop() {
        videoPushJob?.cancel()
        // CRITICAL: org.webrtc.VideoSource silently drops ALL onFrameCaptured() calls until onCapturerStarted(true) is signaled!
        runCatching { videoSource?.capturerObserver?.onCapturerStarted(true) }
        pushedFrameCount = 0
        videoPushJob = frameScope.launch {
            while (isActive && !closed) {
                pushSingleVideoFrameLocked()
                delay(650L) // ~1.5 FPS keeps live screen motion & chat transitions responsive!
            }
        }
    }

    private suspend fun pushSingleVideoFrameLocked() {
        if (closed) return
        videoPushMutex.withLock {
            if (closed) return
            val bmp = runCatching { callbacks.captureVideoBitmap() }.getOrNull() ?: return
            if (bmp.isRecycled) return
            try {
                val nextNum = ++pushedFrameCount
                pushBitmapFrame(bmp, nextNum)
            } catch (t: Throwable) {
                Log.w(TAG, "Video frame push warning: ${t.message}")
            } finally {
                runCatching { bmp.recycle() }
            }
        }
    }

    private fun pushBitmapFrame(source: Bitmap, frameNum: Int) {
        val observer = videoSource?.capturerObserver ?: return
        val maxEdge = 1280
        val longEdge = max(source.width, source.height)
        val scaled = if (longEdge > maxEdge) {
            val ratio = maxEdge.toFloat() / longEdge.toFloat()
            val w = ((source.width * ratio).toInt() / 2 * 2).coerceAtLeast(160)
            val h = ((source.height * ratio).toInt() / 2 * 2).coerceAtLeast(160)
            Bitmap.createScaledBitmap(source, w, h, true)
        } else {
            val w = (source.width / 2 * 2).coerceAtLeast(160)
            val h = (source.height / 2 * 2).coerceAtLeast(160)
            if (w == source.width && h == source.height) source else Bitmap.createScaledBitmap(source, w, h, true)
        }
        // Apply 4-edge 0..1000 calibration ticks so WebRTC live tap_xy/drag_xy avoids Y-axis parallax drift.
        val annotated = SetOfMarkRenderer.renderWithNormalizedRuler(scaled)
        try {
            val i420 = bitmapToI420(annotated)
            val frame = VideoFrame(i420, 0, SystemClock.elapsedRealtimeNanos())
            try {
                observer.onFrameCaptured(frame)
                if (frameNum == 1 || frameNum % 15 == 0) {
                    Log.i(TAG, "Pushed WebRTC screen video frame #$frameNum (${annotated.width}x${annotated.height})")
                }
            } finally {
                frame.release()
            }
        } finally {
            if (annotated !== scaled && annotated !== source) annotated.recycle()
            if (scaled !== source) scaled.recycle()
        }
    }

    private fun bitmapToI420(bitmap: Bitmap): JavaI420Buffer {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val i420 = JavaI420Buffer.allocate(w, h)
        val yBuf = i420.dataY.duplicate()
        val uBuf = i420.dataU.duplicate()
        val vBuf = i420.dataV.duplicate()
        val yStride = i420.strideY
        val uStride = i420.strideU
        val vStride = i420.strideV
        val uvWidth = (w + 1) / 2
        val yRowBytes = ByteArray(w)
        val uRowBytes = ByteArray(uvWidth)
        val vRowBytes = ByteArray(uvWidth)

        for (row in 0 until h) {
            val yRow = row * yStride
            val uvRow = (row shr 1) * uStride
            val vvRow = (row shr 1) * vStride
            val pxRow = row * w
            val writeUvRow = (row and 1) == 0
            for (col in 0 until w) {
                val c = pixels[pxRow + col]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yRowBytes[col] = y.coerceIn(0, 255).toByte()
                if (writeUvRow && (col and 1) == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    val uvCol = col shr 1
                    uRowBytes[uvCol] = u.coerceIn(0, 255).toByte()
                    vRowBytes[uvCol] = v.coerceIn(0, 255).toByte()
                }
            }
            yBuf.position(yRow)
            yBuf.put(yRowBytes, 0, w)
            if (writeUvRow) {
                uBuf.position(uvRow)
                uBuf.put(uRowBytes, 0, uvWidth)
                vBuf.position(vvRow)
                vBuf.put(vRowBytes, 0, uvWidth)
            }
        }
        return i420
    }

    private suspend fun awaitSdp(action: (SdpObserver) -> Unit): SessionDescription? {
        val deferred = CompletableDeferred<SessionDescription?>()
        action(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                deferred.complete(sdp)
            }

            override fun onSetSuccess() {
                deferred.complete(null)
            }

            override fun onCreateFailure(error: String?) {
                deferred.completeExceptionally(IllegalStateException(error ?: "SDP create failure"))
            }

            override fun onSetFailure(error: String?) {
                deferred.completeExceptionally(IllegalStateException(error ?: "SDP set failure"))
            }
        })
        return withTimeout(8_000L) { deferred.await() }
    }

    private fun activateCommunicationAudioMode() {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val curMode = am.mode
            if (curMode == AudioManager.MODE_IN_CALL || curMode == AudioManager.MODE_RINGTONE) {
                Log.w(TAG, "Skipping MODE_IN_COMMUNICATION because active phone call detected (mode=$curMode)")
                return
            }
            if (!audioModeOwned) {
                savedAudioMode = curMode
                audioModeOwned = true
            }
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devices = am.availableCommunicationDevices
                val externalHeadset = devices.firstOrNull { d ->
                    d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        d.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        d.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                val target = externalHeadset ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (target != null) {
                    val ok = am.setCommunicationDevice(target)
                    Log.i(TAG, "WebRTC HW-AEC audio active: MODE_IN_COMMUNICATION -> deviceType=${target.type} ok=$ok")
                }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
                Log.i(TAG, "WebRTC HW-AEC audio active: MODE_IN_COMMUNICATION (legacy speakerphone)")
            }
        }.onFailure { e ->
            Log.w(TAG, "activateCommunicationAudioMode warning: ${e.message}")
        }
    }

    private fun restoreAudioMode() {
        if (!audioModeOwned) return
        audioModeOwned = false
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
            if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = savedAudioMode
            }
            Log.i(TAG, "WebRTC audio mode restored to $savedAudioMode")
        }.onFailure { e ->
            Log.w(TAG, "restoreAudioMode warning: ${e.message}")
        }
    }

    private fun disposePeerOnly() {
        transcriptSources.clear()
        pendingFunctionSteps.clear()
        dispatchedCallIds.clear()
        videoPushJob?.cancel()
        videoPushJob = null
        runCatching { videoSource?.capturerObserver?.onCapturerStopped() }
        runCatching { micTrack?.setEnabled(false) }
        runCatching { screenTrack?.setEnabled(false) }
        runCatching { eventsChannel?.unregisterObserver() }
        runCatching { eventsChannel?.dispose() }
        eventsChannel = null
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
        runCatching { micTrack?.dispose() }
        micTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null
        runCatching { screenTrack?.dispose() }
        screenTrack = null
        runCatching { videoSource?.dispose() }
        videoSource = null
        runCatching { factory?.dispose() }
        factory = null
        runCatching { eglBase?.release() }
        eglBase = null
        restoreAudioMode()
    }

    override fun close() {
        if (closed) return
        closed = true
        videoPushJob?.cancel()
        videoPushJob = null
        scope.launch {
            disposePeerOnly()
            runCatching { workerDispatcher.close() }
            runCatching { workerExecutor.shutdownNow() }
        }
    }

    companion object {
        private const val TAG = "SkydiveWebRTC"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val SDP_MEDIA = "application/sdp".toMediaType()
        private val CANDIDATE_WEBRTC_MODELS = listOf(
            "gemini-live-1",
            "gemini-live-duplex-1"
        )

        @Volatile
        private var initialized = false

        @Synchronized
        private fun ensureWebRtcInitialized(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            initialized = true
        }
    }
}
