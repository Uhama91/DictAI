package com.kafkasl.phonewhisper

internal object SyncPreferenceContract {
    private val forbiddenSubstrings = listOf(
        "key", "token", "secret", "password", "credential", "auth", "cookie", "session"
    )

    fun isForbiddenSecretKey(prefName: String): Boolean {
        val lower = prefName.lowercase()
        return forbiddenSubstrings.any { lower.contains(it) }
    }

    fun isValidPrefName(prefName: String): Boolean {
        if (!Regex("^[a-z][a-z0-9_]{0,63}$").matches(prefName)) return false
        return !isForbiddenSecretKey(prefName)
    }

    fun isValidRemotePrefValue(value: String): Boolean {
        return value.length <= 256 && value.none { it.code < 32 }
    }

    fun isAllowedLocalFormattingEngine(value: String): Boolean {
        return value in setOf("cloud", "off", "local")
    }
}
