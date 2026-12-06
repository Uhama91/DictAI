package com.kafkasl.phonewhisper

import android.content.Context

internal class OverlaySuppressionPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("dictai_overlay_suppression", Context.MODE_PRIVATE)

    init {
        if (!prefs.contains("initialized")) {
            val editor = prefs.edit()
            editor.putBoolean("initialized", true)
            editor.putBoolean("auto_hide_on_camera", true)
            editor.putBoolean("auto_hide_on_permission_dialogs", true)
            editor.putStringSet("excluded_packages", OverlaySuppressionPolicy.DEFAULT_EXCLUDED_PACKAGES)
            editor.apply()
        }
    }

    var manualHidden: Boolean
        get() = prefs.getBoolean("manual_hidden", false)
        set(value) {
            prefs.edit().putBoolean("manual_hidden", value).apply()
            OverlaySuppressionBridge.notifyPrefsChanged()
        }

    var autoHideOnCamera: Boolean
        get() = prefs.getBoolean("auto_hide_on_camera", true)
        set(value) {
            prefs.edit().putBoolean("auto_hide_on_camera", value).apply()
            OverlaySuppressionBridge.notifyPrefsChanged()
        }

    var autoHideOnPermissionDialogs: Boolean
        get() = prefs.getBoolean("auto_hide_on_permission_dialogs", true)
        set(value) {
            prefs.edit().putBoolean("auto_hide_on_permission_dialogs", value).apply()
            OverlaySuppressionBridge.notifyPrefsChanged()
        }

    val excludedPackages: Set<String>
        get() {
            val raw = prefs.getStringSet("excluded_packages", null)
            return raw?.toSet() ?: OverlaySuppressionPolicy.DEFAULT_EXCLUDED_PACKAGES
        }

    fun setExcluded(packageName: String, excluded: Boolean) {
        val current = excludedPackages.toMutableSet()
        val changed = if (excluded) current.add(packageName) else current.remove(packageName)
        if (changed) {
            prefs.edit().putStringSet("excluded_packages", current).apply()
            OverlaySuppressionBridge.notifyPrefsChanged()
        }
    }
}
