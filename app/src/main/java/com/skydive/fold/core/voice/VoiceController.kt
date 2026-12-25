package com.skydive.fold.core.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Hands-free continuous Speech-to-Text controller with live smoothed RMS audio level (0f..1f)
 * so the minimalist Skydive orb breathes and morphs organically in real time as you speak.
 */
class VoiceController(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsInitializing = false
    private var ttsReady = false
    private var pendingTtsSpeech: Pair<String, String>? = null

    private val _handsFreeEnabled = MutableStateFlow(false)
    val handsFreeEnabled: StateFlow<Boolean> = _handsFreeEnabled.asStateFlow()

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private var activeLanguage: String = "th-TH"
    private var partialCb: ((String) -> Unit)? = null
    private var finalCb: ((String) -> Unit)? = null
    private var fatalErrorCb: ((String) -> Unit)? = null
    private var isPausedForAgent = false
    private var isSpeakingTts = false
    private var consecutiveSilentErrors = 0
    private var consecutiveHardErrors = 0

    private val restartRunnable = Runnable {
        if (_handsFreeEnabled.value && !isPausedForAgent && !isSpeakingTts) {
            beginRecognitionSession()
        }
    }

    /**
     * Lazy TTS initialization: never binds system TextToSpeech service during SkydiveApp.onCreate().
     */
    private fun ensureTtsInitialized() {
        if (tts != null || ttsInitializing) return
        ttsInitializing = true
        runCatching {
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsInitializing = false
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            isSpeakingTts = true
                        }

                        override fun onDone(utteranceId: String?) {
                            isSpeakingTts = false
                            if (_handsFreeEnabled.value && !isPausedForAgent) {
                                scheduleRestart(280L)
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            isSpeakingTts = false
                            if (_handsFreeEnabled.value && !isPausedForAgent) {
                                scheduleRestart(350L)
                            }
                        }
                    })
                    pendingTtsSpeech?.let { (txt, lang) ->
                        pendingTtsSpeech = null
                        speak(txt, lang)
                    }
                } else {
                    pendingTtsSpeech = null
                }
            }
        }.onFailure {
            ttsInitializing = false
            ttsReady = false
            pendingTtsSpeech = null
        }
    }

    fun startHandsFree(
        languageTag: String,
        onPartial: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onFatalError: (String) -> Unit
    ) {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onFatalError("ไม่มีบริการรู้จำเสียงบนอุปกรณ์นี้")
                return@post
            }
            activeLanguage = languageTag.ifBlank { "th-TH" }
            partialCb = onPartial
            finalCb = onFinalResult
            fatalErrorCb = onFatalError
            isPausedForAgent = false
            consecutiveSilentErrors = 0
            consecutiveHardErrors = 0
            _handsFreeEnabled.value = true
            beginRecognitionSession()
        }
    }

    fun stopHandsFree() {
        mainHandler.post {
            _handsFreeEnabled.value = false
            isPausedForAgent = false
            mainHandler.removeCallbacks(restartRunnable)
            teardownRecognizer()
            _audioLevel.value = 0f
        }
    }

    /**
     * Temporarily pauses mic capture while Skydive is acting or speaking so it doesn't hear itself.
     */
    fun pauseForAgentExecution() {
        mainHandler.post {
            isPausedForAgent = true
            mainHandler.removeCallbacks(restartRunnable)
            teardownRecognizer()
            _audioLevel.value = 0f
        }
    }

    /**
     * Automatically resumes hands-free listening right after Skydive finishes a task.
     */
    fun resumeIfHandsFreeActive() {
        mainHandler.post {
            isPausedForAgent = false
            if (_handsFreeEnabled.value && !isSpeakingTts && !_isListening.value) {
                scheduleRestart(320L)
            }
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun beginRecognitionSession() {
        teardownRecognizer()
        val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (recognizer == null) {
            _handsFreeEnabled.value = false
            fatalErrorCb?.invoke("เริ่มต้นไมโครโฟนไม่สำเร็จ")
            return
        }
        speechRecognizer = recognizer

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                _isListening.value = true
                _audioLevel.value = 0.08f
            }

            override fun onBeginningOfSpeech() {
                _audioLevel.value = 0.25f
            }

            override fun onRmsChanged(rmsdB: Float) {
                // Normalize Android RMS dB (~ -2..10 dB) into smooth 0..1 amplitude
                val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                val prev = _audioLevel.value
                _audioLevel.value = prev * 0.45f + normalized * 0.55f
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                _audioLevel.value = 0.05f
            }

            override fun onError(error: Int) {
                _isListening.value = false
                _audioLevel.value = 0f
                when (error) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        _handsFreeEnabled.value = false
                        fatalErrorCb?.invoke("ยังไม่ได้อนุญาตให้ใช้ไมโครโฟน")
                    }
                    // Normal silence / timeout / busy in continuous hands-free mode -> silently re-arm!
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                    SpeechRecognizer.ERROR_CLIENT -> {
                        consecutiveHardErrors = 0
                        if (_handsFreeEnabled.value && !isPausedForAgent && !isSpeakingTts) {
                            consecutiveSilentErrors = (consecutiveSilentErrors + 1).coerceAtMost(4)
                            val backoff = 420L + (consecutiveSilentErrors * 160L)
                            scheduleRestart(backoff)
                        }
                    }
                    else -> {
                        // Bound network/audio errors with exponential backoff to prevent infinite 800ms loops
                        consecutiveHardErrors++
                        if (consecutiveHardErrors >= 6) {
                            _handsFreeEnabled.value = false
                            fatalErrorCb?.invoke("การรู้จำเสียงขัดข้อง (error $error) แตะ Orb เพื่อลองอีกครั้ง")
                        } else if (_handsFreeEnabled.value && !isPausedForAgent && !isSpeakingTts) {
                            val backoff = (1000L * (1L shl (consecutiveHardErrors - 1).coerceAtMost(3))).coerceAtMost(8000L)
                            scheduleRestart(backoff)
                        }
                    }
                }
            }

            override fun onResults(results: Bundle?) {
                _isListening.value = false
                _audioLevel.value = 0f
                consecutiveSilentErrors = 0
                consecutiveHardErrors = 0
                val best = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (best.isNotEmpty()) {
                    finalCb?.invoke(best)
                } else if (_handsFreeEnabled.value && !isPausedForAgent && !isSpeakingTts) {
                    scheduleRestart(300L)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    partialCb?.invoke(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, activeLanguage)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, activeLanguage)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // Snappy finalization for short commands (e.g. "เพิ่มเสียง", "เปิดไฟฉาย") while allowing natural pauses
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1200L)
        }
        runCatching { recognizer.startListening(intent) }.onFailure {
            if (_handsFreeEnabled.value && !isPausedForAgent) {
                scheduleRestart(700L)
            }
        }
    }

    private fun teardownRecognizer() {
        _isListening.value = false
        runCatching {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
    }

    fun speak(text: String, languageTag: String) {
        if (text.isBlank()) return
        mainHandler.post {
            if (!ttsReady) {
                pendingTtsSpeech = text to languageTag.ifBlank { activeLanguage }
                ensureTtsInitialized()
                return@post
            }
            isSpeakingTts = true
            teardownRecognizer()
            val locale = Locale.forLanguageTag(languageTag.ifBlank { activeLanguage })
            tts?.language = locale
            val res = tts?.speak(text.take(260), TextToSpeech.QUEUE_FLUSH, null, "skydive_reply")
            if (res == null || res == TextToSpeech.ERROR) {
                isSpeakingTts = false
            }
        }
    }

    fun stopSpeaking() {
        mainHandler.post {
            isSpeakingTts = false
            pendingTtsSpeech = null
            runCatching { tts?.stop() }
        }
    }

    fun shutdown() {
        mainHandler.post {
            _handsFreeEnabled.value = false
            isPausedForAgent = false
            isSpeakingTts = false
            pendingTtsSpeech = null
            mainHandler.removeCallbacks(restartRunnable)
            teardownRecognizer()
            runCatching {
                tts?.stop()
                tts?.shutdown()
            }
            tts = null
            ttsReady = false
            ttsInitializing = false
            _audioLevel.value = 0f
        }
    }
}
