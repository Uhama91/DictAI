package com.kafkasl.phonewhisper

import java.io.IOException

internal object SyncDiagnostic {
    private val tokenRegex = Regex("(?:bearer|token|secret|key|password|credential|auth|cookie|session)[\\s:=]+\\S+|sk-\\S+|[A-Za-z0-9-_]+\\.[A-Za-z0-9-_]+\\.[A-Za-z0-9-_]+|[\\w.-]+@[\\w.-]+\\.\\w+", RegexOption.IGNORE_CASE)

    fun formatError(throwable: Throwable): String {
        val rawMessage = throwable.message ?: throwable.javaClass.simpleName
        val sanitized = tokenRegex.replace(rawMessage, "[sanitized]")
        return when (throwable) {
            is SyncHttpException -> "Erreur serveur (HTTP ${throwable.code}): $sanitized"
            is IOException -> "Réseau indisponible: $sanitized"
            is IllegalArgumentException -> "Erreur de données: $sanitized"
            else -> "Erreur interne (${throwable.javaClass.simpleName}): $sanitized"
        }
    }

    fun summaryLabel(connected: Boolean, status: String, deviceCount: Int, lastSyncedAt: Long): String {
        if (!connected) return when (status) {
            "data_error", "network_error", "reconnect", "login_error" -> "Erreur · appuyer pour inspecter"
            "connecting" -> "Synchronisation en cours..."
            else -> "Mode local · appuyer pour connecter"
        }
        return when (status) {
            "data_error", "network_error", "reconnect", "login_error" -> "Erreur · appuyer pour inspecter"
            "synced" -> "Synchronisé · $deviceCount appareil${if (deviceCount > 1) "s" else ""}"
            "pending", "syncing", "connecting" -> "Synchronisation en cours..."
            else -> "Connecté"
        }
    }

    fun summaryLabel(coord: PreferenceSyncCoordinator): String =
        summaryLabel(coord.currentSession() != null, coord.status(), coord.deviceCount(), coord.lastSyncedAt())
}
