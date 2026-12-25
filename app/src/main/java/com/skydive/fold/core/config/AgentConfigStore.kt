package com.skydive.fold.core.config

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

enum class AgentMode(val label: String) {
    ACTION("ลงมือ"),
    GUIDANCE("แนะนำ")
}

enum class ThemePreference(val label: String) {
    DARK("Obsidian Dark"),
    LIGHT("Cloud Light"),
    SYSTEM("ตามระบบ")
}

/**
 * Skydive Fold 4.0 — Pure Single-Engine Configuration:
 * - Layer 0: Instant Local Fast-Path (Rp 0, <0.2s)
 * - Layer 1: Single-Connection Google Gemini Live (WebRTC primary + Bidi WebSocket seamless fallback)
 * Zero multi-provider / Split-Brain / DeepBrain / NPU bloat.
 */
data class AgentConfig(
    val geminiApiKey: String = "",
    val customGeminiModel: String = "",
    // Layer 0: Local deterministic fast-path (Rp 0, <0.2s)
    val enableFastPath: Boolean = true,
    // Fast high-limit default: direct Bidi WebSocket with Gemini 4 Live (WebRTC optional)
    val enableLiveWebRtc: Boolean = false,
    val geminiLiveVoice: String = "Aoede",
    // UX, 2-Finger Cursor & Safety
    val defaultMode: AgentMode = AgentMode.ACTION,
    val confirmSensitiveActions: Boolean = true,
    val confirmCountdownSeconds: Int = 3,
    val speechLanguage: String = "th-TH",
    val speakReplies: Boolean = true,
    val themePreference: ThemePreference = ThemePreference.DARK,
    val enablePrivacyRedaction: Boolean = true,
    val enableGlidingCursor: Boolean = true,
    val enableWakeWord: Boolean = true,
    val requireProjectionOnWakeWord: Boolean = true,
    val autoDuckMediaDuringLive: Boolean = true,
    val enableShizukuBackend: Boolean = true,
    val enableMediaProjectionVision: Boolean = true,
    val enableWindowOnlyScreenshot: Boolean = true
) {
    val hasGeminiLiveReady: Boolean
        get() = geminiApiKey.trim().isNotBlank()

    val hasCloudCredentials: Boolean
        get() = geminiApiKey.trim().isNotBlank()

    val activeApiKey: String
        get() = geminiApiKey.trim()

    val activeClassicModelId: String
        get() {
            val custom = customGeminiModel.trim()
            if (custom.isEmpty() || looksLikeApiKey(custom) || isRetiredGeminiModel(custom)) {
                return DEFAULT_CLASSIC_MODEL
            }
            return custom
        }

    val customModelLooksLikeKey: Boolean
        get() = looksLikeApiKey(customGeminiModel.trim())

    companion object {
        const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val DEFAULT_CLASSIC_MODEL = "gemini-3.5-flash-lite"
    }
}

class AgentConfigStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("skydive_fold_config", Context.MODE_PRIVATE)
    private val ioScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )
    private val cipherCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
    @Volatile
    private var hadTransientDecryptFailure = false

    private val _config = MutableStateFlow(load())
    val config: StateFlow<AgentConfig> = _config.asStateFlow()

    fun update(transform: (AgentConfig) -> AgentConfig) {
        val updated = synchronized(this) {
            val next = transform(_config.value)
            _config.value = next
            next
        }
        ioScope.launch { save(updated) }
    }

    private fun encryptCached(prefKey: String, plaintext: String, existingRaw: String): String {
        if (plaintext.isBlank()) {
            if (hadTransientDecryptFailure && KeystoreSecretBox.isEncrypted(existingRaw)) {
                return existingRaw
            }
            cipherCache.remove(prefKey)
            return ""
        }
        val cached = cipherCache[prefKey]
        if (cached != null && cached.first == plaintext) return cached.second
        val enc = KeystoreSecretBox.encrypt(plaintext)
        cipherCache[prefKey] = plaintext to enc
        return enc
    }

    private fun load(): AgentConfig {
        val mode = runCatching {
            AgentMode.valueOf(prefs.getString("default_mode", AgentMode.ACTION.name)!!)
        }.getOrDefault(AgentMode.ACTION)

        val theme = runCatching {
            ThemePreference.valueOf(prefs.getString("theme_pref", ThemePreference.DARK.name)!!)
        }.getOrDefault(ThemePreference.DARK)

        val rawGeminiKey = prefs.getString("gemini_key", "") ?: ""
        val decGemini = KeystoreSecretBox.decryptOrNull(rawGeminiKey)
        hadTransientDecryptFailure = (decGemini == null)

        var loadedGeminiKey = decGemini.orEmpty().also {
            if (it.isNotBlank() && KeystoreSecretBox.isEncrypted(rawGeminiKey)) {
                cipherCache["gemini_key"] = it to rawGeminiKey
            }
        }
        var loadedCustomModel = prefs.getString("custom_model_GEMINI", "")
            ?.ifBlank { prefs.getString("custom_model", "") ?: "" }
            .orEmpty()

        var autoHealed = !hadTransientDecryptFailure &&
            rawGeminiKey.isNotBlank() && !KeystoreSecretBox.isEncrypted(rawGeminiKey)

        if (looksLikeApiKey(loadedCustomModel) && loadedGeminiKey.isBlank()) {
            loadedGeminiKey = loadedCustomModel.trim()
            loadedCustomModel = ""
            autoHealed = true
        }
        if (isRetiredGeminiModel(loadedCustomModel)) {
            loadedCustomModel = ""
            autoHealed = true
        }

        val rawSpeechLang = prefs.getString("speech_lang", "th-TH")?.trim().orEmpty()
        val normSpeechLang = rawSpeechLang.replace('_', '-').lowercase(Locale.ROOT)
        val loadedSpeechLang = if (rawSpeechLang.isBlank() ||
            normSpeechLang == "id" || normSpeechLang == "in" ||
            normSpeechLang.startsWith("id-") || normSpeechLang.startsWith("in-")
        ) {
            autoHealed = true
            "th-TH"
        } else {
            rawSpeechLang
        }

        // One-time migration: Gemini 4 Live over Bidi WS is now the fast, high-free-limit primary path.
        // Existing installs that had WebRTC on move to Gemini 4 Live automatically; users can still re-enable WebRTC.
        val gemini4LiveMigrated = prefs.getBoolean("gemini4_live_ws_default_v1", false)
        val loadedEnableLiveWebRtc = if (!gemini4LiveMigrated) {
            prefs.edit().putBoolean("gemini4_live_ws_default_v1", true).apply()
            autoHealed = true
            false
        } else {
            prefs.getBoolean("enable_live_webrtc", false)
        }

        val wakeMigrated = prefs.getBoolean("halo_sky_v4_enabled_once", false)
        val loadedWakeWord = if (!wakeMigrated) {
            prefs.edit().putBoolean("halo_sky_v4_enabled_once", true).apply()
            autoHealed = true
            true
        } else {
            prefs.getBoolean("enable_wake_word", true)
        }

        val configObj = AgentConfig(
            geminiApiKey = loadedGeminiKey,
            customGeminiModel = loadedCustomModel,
            enableFastPath = prefs.getBoolean("enable_fast_path", true),
            enableLiveWebRtc = loadedEnableLiveWebRtc,
            geminiLiveVoice = prefs.getString("gemini_live_voice", "Aoede") ?: "Aoede",
            defaultMode = mode,
            confirmSensitiveActions = prefs.getBoolean("confirm_sensitive", true),
            confirmCountdownSeconds = prefs.getInt("confirm_countdown", 3),
            speechLanguage = loadedSpeechLang,
            speakReplies = prefs.getBoolean("speak_replies", true),
            themePreference = theme,
            enablePrivacyRedaction = prefs.getBoolean("enable_privacy_redaction", true),
            enableGlidingCursor = prefs.getBoolean("enable_gliding_cursor", true),
            enableWakeWord = loadedWakeWord,
            requireProjectionOnWakeWord = prefs.getBoolean("require_projection_on_wake_word", true),
            autoDuckMediaDuringLive = prefs.getBoolean("auto_volume_dip_live_v3", true),
            enableShizukuBackend = prefs.getBoolean("enable_shizuku_backend", true),
            enableMediaProjectionVision = prefs.getBoolean("enable_media_projection_vision", true),
            enableWindowOnlyScreenshot = prefs.getBoolean("enable_window_only_screenshot", true)
        )
        if (autoHealed) save(configObj)
        return configObj
    }

    private fun save(c: AgentConfig) {
        prefs.edit()
            .putInt("prefs_version", 6)
            .putString("gemini_key", encryptCached("gemini_key", c.geminiApiKey, prefs.getString("gemini_key", "") ?: ""))
            .putString("custom_model_GEMINI", c.customGeminiModel)
            .putBoolean("enable_fast_path", c.enableFastPath)
            .putBoolean("enable_live_webrtc", c.enableLiveWebRtc)
            .putString("gemini_live_voice", c.geminiLiveVoice)
            .putString("default_mode", c.defaultMode.name)
            .putBoolean("confirm_sensitive", c.confirmSensitiveActions)
            .putInt("confirm_countdown", c.confirmCountdownSeconds)
            .putString("speech_lang", c.speechLanguage)
            .putBoolean("speak_replies", c.speakReplies)
            .putString("theme_pref", c.themePreference.name)
            .putBoolean("enable_privacy_redaction", c.enablePrivacyRedaction)
            .putBoolean("enable_gliding_cursor", c.enableGlidingCursor)
            .putBoolean("enable_wake_word", c.enableWakeWord)
            .putBoolean("require_projection_on_wake_word", c.requireProjectionOnWakeWord)
            .putBoolean("auto_volume_dip_live_v3", c.autoDuckMediaDuringLive)
            .putBoolean("enable_shizuku_backend", c.enableShizukuBackend)
            .putBoolean("enable_media_projection_vision", c.enableMediaProjectionVision)
            .putBoolean("enable_window_only_screenshot", c.enableWindowOnlyScreenshot)
            .apply()
    }
}

fun isRetiredGeminiModel(model: String): Boolean {
    val clean = model.trim().removePrefix("models/").lowercase()
    return clean == "gemini-2.5-flash" ||
        clean == "gemini-2.5-flash-lite" ||
        clean == "gemini-2.0-flash" ||
        clean == "gemini-2.0-flash-exp"
}

/**
 * Guards against accidentally pasting an API key into the Model ID field.
 */
fun looksLikeApiKey(value: String): Boolean {
    if (value.isBlank()) return false
    if (value.startsWith("sk-") || value.startsWith("AIza") || value.startsWith("gsk_")) return true
    if (Regex("^[0-9a-fA-F]{24,}\\.[A-Za-z0-9_-]{8,}$").matches(value)) return true
    return value.length >= 42 && !value.contains('/')
}
