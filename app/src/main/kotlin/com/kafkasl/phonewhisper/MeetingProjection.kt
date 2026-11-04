package com.kafkasl.phonewhisper

class MeetingProjection(initialTurns: List<SpeakerTurn> = emptyList()) {
    private val _turns = mutableListOf<SpeakerTurn>().apply { addAll(initialTurns) }
    private val _participants = mutableMapOf<Int, MeetingParticipant>()

    val turns: List<SpeakerTurn> get() = _turns.toList()
    val participants: Map<Int, MeetingParticipant> get() = _participants.toMap()

    fun getParticipantName(speakerIndex: Int): String {
        return _participants[speakerIndex]?.displayName ?: "Personne ${speakerIndex + 1}"
    }

    fun appendTurns(newTurns: List<SpeakerTurn>): List<SpeakerTurn> {
        for (turn in newTurns) {
            if (!_participants.containsKey(turn.speakerIndex)) {
                _participants[turn.speakerIndex] = MeetingParticipant(turn.speakerIndex)
            }
            _turns.add(turn)
        }
        return turns
    }

    fun renameParticipant(speakerIndex: Int, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isNotEmpty()) {
            _participants[speakerIndex] = MeetingParticipant(speakerIndex, trimmed)
        }
    }

    fun toMarkdown(meetingTitle: String): String = buildString {
        appendLine("# $meetingTitle")
        appendLine()
        for (turn in _turns) {
            val name = getParticipantName(turn.speakerIndex)
            val minutes = (turn.timestampMs / 60000)
            val seconds = (turn.timestampMs % 60000) / 1000
            val timeFormatted = "%02d:%02d".format(minutes, seconds)
            appendLine("**$name** ($timeFormatted) :")
            appendLine(turn.text)
            appendLine()
        }
    }
}
