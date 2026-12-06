package com.kafkasl.phonewhisper

import android.content.Context

internal class AccessibilityHealthStore(context: Context) {
    private val prefs = context.getSharedPreferences("accessibility_health_store", Context.MODE_PRIVATE)

    var wasEverConnected: Boolean
        get() = prefs.getBoolean("was_ever_connected", false)
        set(value) = prefs.edit().putBoolean("was_ever_connected", value).apply()

    var lastConnectedAtMs: Long
        get() = prefs.getLong("last_connected_at_ms", 0L)
        set(value) = prefs.edit().putLong("last_connected_at_ms", value).apply()

    fun markConnected(nowMs: Long = System.currentTimeMillis()) {
        wasEverConnected = true
        lastConnectedAtMs = nowMs
    }

    fun recordDisconnect(nowMs: Long = System.currentTimeMillis()) {
        disconnectCount = disconnectCount + 1
        lastDisconnectedAtMs = nowMs
    }

    var disconnectCount: Int
        get() = prefs.getInt("disconnect_count", 0)
        set(value) = prefs.edit().putInt("disconnect_count", value).apply()

    var lastDisconnectedAtMs: Long
        get() = prefs.getLong("last_disconnected_at_ms", 0L)
        set(value) = prefs.edit().putLong("last_disconnected_at_ms", value).apply()
}
