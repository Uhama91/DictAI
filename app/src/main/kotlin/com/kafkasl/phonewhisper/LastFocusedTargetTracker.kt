package com.kafkasl.phonewhisper

import android.os.SystemClock

internal class LastFocusedTargetTracker<T : Any>(
    private val ownPackageName: String,
    private val ttlMs: Long = 30_000L,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val onEvict: (T) -> Unit = {},
    private val cloneTarget: (T) -> T = { it },
) {
    private data class StoredTarget<T>(
        val packageName: String,
        val target: T,
        val recordedAtMs: Long
    )

    private var stored: StoredTarget<T>? = null

    @Synchronized
    fun record(packageName: String?, target: T, isSensitive: Boolean) {
        if (packageName.isNullOrBlank() || packageName == ownPackageName || isSensitive || isImePackage(packageName)) {
            onEvict(target)
            return
        }
        val old = stored
        if (old != null && old.target !== target) {
            onEvict(old.target)
        }
        stored = StoredTarget(packageName, target, nowMs())
    }

    @Synchronized
    fun onWindowPackageChanged(packageName: String?) {
        if (packageName.isNullOrBlank() || packageName == ownPackageName || isImePackage(packageName)) {
            return
        }
        val currentStored = stored
        if (currentStored != null && currentStored.packageName != packageName) {
            stored = null
            onEvict(currentStored.target)
        }
    }

    @Synchronized
    fun current(activeExternalPackage: String?): T? {
        val currentStored = stored ?: return null
        if (nowMs() - currentStored.recordedAtMs > ttlMs) {
            stored = null
            onEvict(currentStored.target)
            return null
        }
        if (!activeExternalPackage.isNullOrBlank() &&
            activeExternalPackage != ownPackageName &&
            !isImePackage(activeExternalPackage) &&
            activeExternalPackage != currentStored.packageName
        ) {
            return null
        }
        return runCatching { cloneTarget(currentStored.target) }.getOrNull()
    }

    @Synchronized
    fun clear() {
        val currentStored = stored
        stored = null
        if (currentStored != null) {
            onEvict(currentStored.target)
        }
    }

    private fun isImePackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("inputmethod") || lower.contains("gboard") || lower.contains("latin")
    }
}
