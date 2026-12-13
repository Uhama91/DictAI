package com.kafkasl.phonewhisper

import java.io.IOException
import java.util.concurrent.ExecutionException

internal object SyncDiagnostic {
    private val tokenRegex = Regex("(?:bearer|token|secret|key|password|credential|auth|cookie|session)[\\s:=]+\\S+|sk-\\S+|[A-Za-z0-9-_]+\\.[A-Za-z0-9-_]+\\.[A-Za-z0-9-_]+|[\\w.%+-]+@[\\w.-]+\\.\\w+", RegexOption.IGNORE_CASE)

    fun formatError(throwable: Throwable): String {
        var unwrapped = throwable
        while (unwrapped is ExecutionException && unwrapped.cause != null) {
            unwrapped = unwrapped.cause!!
        }
        val rawMessage = unwrapped.message ?: unwrapped.javaClass.simpleName
        val sanitized = tokenRegex.replace(rawMessage, "[sanitized]")
        val formatted = when (unwrapped) {
            is SyncHttpException -> "Erreur serveur (HTTP ${unwrapped.code}): $sanitized"
            is IOException -> "Réseau indisponible: $sanitized"
            is IllegalArgumentException -> "Erreur de données: $sanitized"
            else -> "Erreur interne (${unwrapped.javaClass.simpleName}): $sanitized"
        }
        return formatted.take(240)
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
