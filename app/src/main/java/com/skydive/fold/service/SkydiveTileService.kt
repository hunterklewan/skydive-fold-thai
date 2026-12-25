package com.skydive.fold.service

import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.skydive.fold.SkydiveApp
import com.skydive.fold.core.device.AccessibilityShortcutHelper
import com.skydive.fold.core.live.LiveConnectionStatus

/**
 * Samsung One UI 8 Quick Settings Tile ("Skydive Live") — inspired by Joyride on Google Pixel.
 * Lets the user start/stop Skydive Live 2-way voice+vision session from ANY app in 1 tap,
 * or jump directly to Skydive's Accessibility activation page when returning from Mode m-Banking!
 */
class SkydiveTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        // Security: never activate microphone/Live session from a locked screen!
        if (isLocked) {
            unlockAndRun { handleTileAction() }
        } else {
            handleTileAction()
        }
    }

    private fun handleTileAction() {
        val app = SkydiveApp.instance
        val cfg = app.configStore.config.value

        if (!SkydiveAccessibilityService.isConnected.value) {
            val intent = AccessibilityShortcutHelper.buildDirectAccessibilityIntent(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    301,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                runCatching { startActivityAndCollapse(pi) }
            } else {
                @Suppress("DEPRECATION")
                runCatching { startActivityAndCollapse(intent) }
            }
            refreshTileState()
            return
        }

        if (app.liveEngine.state.value.isActive) {
            app.liveEngine.stopSession("ถูกปิดจากแผงควบคุมด่วน")
        } else {
            // Collapse Quick Settings shade FIRST so Frame #1 captures the user's app!
            SkydiveAccessibilityService.instance?.dismissNotificationShade()
            app.voiceController.stopHandsFree()
            SkydiveAccessibilityService.instance?.showOrbOverlay()
            app.liveEngine.toggleLiveSession(launcherContext = SkydiveAccessibilityService.instance ?: this)
        }
        refreshTileState()
    }

    private fun refreshTileState() {
        val tile = qsTile ?: return
        val liveState = SkydiveApp.instance.liveEngine.state.value
        val connected = SkydiveAccessibilityService.isConnected.value

        // Keep clickable even when Accessibility is OFF so 1 tap re-opens Skydive Accessibility!
        tile.state = when {
            !connected -> Tile.STATE_INACTIVE
            liveState.isActive -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.label = "สกายน้อย"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !connected -> "แตะ: เปิดสกายน้อย"
                liveState.status == LiveConnectionStatus.CONNECTING -> "กำลังเชื่อมต่อ..."
                liveState.isActive -> "ทำงาน · Live"
                else -> "พร้อม"
            }
        }
        tile.updateTile()
    }
}
