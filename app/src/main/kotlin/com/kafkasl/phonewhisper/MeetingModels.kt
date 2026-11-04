package com.kafkasl.phonewhisper

import java.util.UUID

data class SpeakerTurn(
    val turnId: String = UUID.randomUUID().toString(),
    val speakerIndex: Int,
    val text: String,
    val timestampMs: Long,
)

data class MeetingParticipant(
    val speakerIndex: Int,
    val customName: String? = null,
) {
    val displayName: String get() = customName ?: "Personne ${speakerIndex + 1}"
}

enum class MeetingStatus {
    IDLE,
    RECORDING,
    PAUSED,
    FINALIZING,
    ERROR,
}

data class MeetingUiState(
    val status: MeetingStatus = MeetingStatus.IDLE,
    val durationMs: Long = 0L,
    val turns: List<SpeakerTurn> = emptyList(),
    val participants: Map<Int, MeetingParticipant> = emptyMap(),
    val pendingChunksCount: Int = 0,
    val amplitude: Float = 0f,
    val errorMessage: String? = null,
)
