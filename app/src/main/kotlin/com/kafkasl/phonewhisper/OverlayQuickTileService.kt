package com.kafkasl.phonewhisper

import android.os.Build
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.provider.Settings

internal class OverlayQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        val prefs = OverlaySuppressionPrefs(this)
        val newHidden = !prefs.manualHidden
        prefs.manualHidden = newHidden
        updateTileState()

        if (Settings.canDrawOverlays(this)) {
            val intent = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_REFRESH_SUPPRESSION
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
            }
        }
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val prefs = OverlaySuppressionPrefs(this)
        val hidden = prefs.manualHidden
        tile.state = if (hidden) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        tile.label = "Pastille DictAI"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (hidden) "Masquée" else "Active"
        }
        tile.updateTile()
    }
}
