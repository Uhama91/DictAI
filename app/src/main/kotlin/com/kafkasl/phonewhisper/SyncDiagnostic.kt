package com.kafkasl.phonewhisper

import java.io.IOException

internal object SyncDiagnostic {
    private val tokenRegex = Regex("(?:bearer|token|secret|key)[^\\s]*", RegexOption.IGNORE_CASE)

    fun formatError(throwable: Throwable): String {
        val rawMessage = throwable.message ?: throwable.javaClass.simpleName
        val sanitized = tokenRegex.replace(rawMessage, "[sanitized]")
        return when (throwable) {
            is SyncHttpException -> "Erreur serveur (${throwable.code}): $sanitized"
            is IOException -> "Erreur réseau: $sanitized"
            else -> sanitized
        }
    }

    fun summaryLabel(connected: Boolean, status: String, deviceCount: Int, lastSyncedAt: Long): String {
        if (!connected) {
            return "Mode local · appuyer pour connecter"
        }
        return when (status) {
            "synced" -> "Synchronisé · $deviceCount appareil${if (deviceCount > 1) "s" else ""}"
            "data_error" -> "Erreur de données · appuyer pour inspecter"
            else -> "Synchronisation en cours..."
        }
    }
}
