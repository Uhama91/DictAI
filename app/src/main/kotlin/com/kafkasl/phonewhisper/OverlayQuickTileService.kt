package com.kafkasl.phonewhisper

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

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

        if (Settings.canDrawOverlays(this) && (OverlayService.isRunning || !newHidden)) {
            val intent = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_REFRESH_SUPPRESSION
            }
            runCatching { startForegroundService(intent) }
        }
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val prefs = OverlaySuppressionPrefs(this)
        val hidden = prefs.manualHidden
        tile.state = if (hidden) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        tile.label = "Pastille DictAI"
        tile.subtitle = if (hidden) "Masquée" else "Active"
        tile.updateTile()
    }

    companion object {
        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context,
                    ComponentName(context, OverlayQuickTileService::class.java)
                )
            }
        }
    }
}
