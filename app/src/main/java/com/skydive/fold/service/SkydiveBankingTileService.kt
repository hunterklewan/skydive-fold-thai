package com.skydive.fold.service

import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.skydive.fold.core.device.AccessibilityShortcutHelper

/**
 * Samsung One UI 8 Quick Settings Tile ("Mode m-Banking"):
 * - When Skydive Accessibility is ON: 1 tap safely pauses Accessibility & hides Orb (`disableSelf()`).
 * - When Mode m-Banking is active (Accessibility OFF): Tile glows ACTIVE; 1 tap jumps straight to
 *   Skydive's Accessibility toggle page so you can turn Sky right back ON!
 */
class SkydiveBankingTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { handleTileClick() }
        } else {
            handleTileClick()
        }
    }

    private fun handleTileClick() {
        if (SkydiveAccessibilityService.isConnected.value) {
            SkydiveAccessibilityService.enterBankingMode()
            refreshTileState(forceBankingActive = true)
        } else {
            openDirectAccessibilitySettings()
        }
    }

    private fun openDirectAccessibilitySettings() {
        val intent = AccessibilityShortcutHelper.buildDirectAccessibilityIntent(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                302,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            runCatching { startActivityAndCollapse(pi) }
        } else {
            @Suppress("DEPRECATION")
            runCatching { startActivityAndCollapse(intent) }
        }
    }

    private fun refreshTileState(forceBankingActive: Boolean = false) {
        val tile = qsTile ?: return
        val bankingActive = forceBankingActive || !SkydiveAccessibilityService.isConnected.value
        tile.label = "โหมด m-Banking"
        tile.state = if (bankingActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (bankingActive) "แตะ: เปิดสกายน้อย" else "สกายน้อยทำงาน"
        }
        tile.updateTile()
    }
}
