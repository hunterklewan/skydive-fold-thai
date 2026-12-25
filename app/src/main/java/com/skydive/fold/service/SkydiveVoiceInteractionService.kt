package com.skydive.fold.service

import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log
import com.skydive.fold.SkydiveApp

class SkydiveVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        Log.d("SkydiveAssist", "SkydiveVoiceInteractionService ready")
    }
}

class SkydiveVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = SkydiveVoiceSession(this)
}

class SkydiveVoiceSession(context: Context) : VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        triggerSkydiveSummon()
        finish()
    }
}

/**
 * Shared instant summon used by Digital Assistant gesture, Side Button 2x, Quick Tile, and Wake Word.
 */
fun triggerSkydiveSummon(initialCommand: String? = null, handsFreeWakeWord: Boolean = false) {
    val app = SkydiveApp.instance
    SkydiveAccessibilityService.instance?.showOrbOverlay()
    val cleanCmd = initialCommand?.trim().orEmpty()
    if (!SkydiveAccessibilityService.isConnected.value) return

    val live = app.liveEngine
    if (live.state.value.isActive) {
        if (cleanCmd.isNotBlank()) {
            live.sendUserText(cleanCmd)
        } else if (!handsFreeWakeWord) {
            live.stopSession("ปิดเซสชัน Live แล้ว")
        }
        return
    }

    app.voiceController.stopHandsFree()
    val cfg = app.configStore.config.value
    val skipProjection = handsFreeWakeWord && !cfg.requireProjectionOnWakeWord
    if (cfg.hasGeminiLiveReady) {
        live.toggleLiveSession(
            launcherContext = SkydiveAccessibilityService.instance ?: app,
            initialPrompt = cleanCmd.ifBlank { null },
            skipProjectionPrompt = skipProjection
        )
    } else if (cleanCmd.isNotBlank()) {
        app.orchestrator.submitCommand(cleanCmd)
    } else {
        live.toggleLiveSession(
            launcherContext = SkydiveAccessibilityService.instance ?: app,
            skipProjectionPrompt = skipProjection
        )
    }
}
