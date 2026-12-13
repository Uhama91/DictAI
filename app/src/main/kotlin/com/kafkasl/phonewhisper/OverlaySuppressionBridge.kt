package com.kafkasl.phonewhisper

import java.util.concurrent.CopyOnWriteArraySet

internal object OverlaySuppressionBridge {
    @Volatile
    private var currentPackage: String? = null
    private val packageListeners = CopyOnWriteArraySet<(String?) -> Unit>()
    private val stateListeners = CopyOnWriteArraySet<() -> Unit>()

    fun onForegroundPackage(packageName: String?) {
        val changed = synchronized(this) {
            if (packageName != currentPackage) {
                currentPackage = packageName
                true
            } else {
                false
            }
        }
        if (changed) {
            for (listener in packageListeners) {
                runCatching { listener(packageName) }
            }
        }
    }

    fun currentForegroundPackage(): String? = currentPackage

    fun observeForegroundPackage(listener: (String?) -> Unit) {
        packageListeners.add(listener)
    }

    fun unobserveForegroundPackage(listener: (String?) -> Unit) {
        packageListeners.remove(listener)
    }

    fun observeStateChanges(listener: () -> Unit) {
        stateListeners.add(listener)
    }

    fun unobserveStateChanges(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    fun notifyPrefsChanged() {
        for (listener in stateListeners) {
            runCatching { listener() }
        }
    }

    fun resetForTests() {
        synchronized(this) {
            currentPackage = null
        }
        packageListeners.clear()
        stateListeners.clear()
    }
}
