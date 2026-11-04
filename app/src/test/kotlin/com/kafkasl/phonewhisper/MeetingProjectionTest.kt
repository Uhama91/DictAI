package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test

class MeetingProjectionTest {
    @Test
    fun testAppendAndRenameTurns() {
        val projection = MeetingProjection()
        val turn1 = SpeakerTurn(turnId = "t1", speakerIndex = 0, text = "Bonjour à tous.", timestampMs = 0)
        val turn2 = SpeakerTurn(turnId = "t2", speakerIndex = 1, text = "Bonjour Thomas.", timestampMs = 5000)

        projection.appendTurns(listOf(turn1, turn2))
        assertEquals(2, projection.turns.size)
        assertEquals("Personne 1", projection.getParticipantName(0))
        assertEquals("Personne 2", projection.getParticipantName(1))

        // Renommer le locuteur 0 en "Thomas"
        projection.renameParticipant(0, "Thomas")
        assertEquals("Thomas", projection.getParticipantName(0))

        // Un nouveau tour avec locuteur 0 doit porter le nom Thomas
        val turn3 = SpeakerTurn(turnId = "t3", speakerIndex = 0, text = "Commençons la réunion.", timestampMs = 10000)
        projection.appendTurns(listOf(turn3))
        assertEquals(3, projection.turns.size)
        assertEquals("Thomas", projection.getParticipantName(projection.turns[2].speakerIndex))

        // Génération Markdown
        val markdown = projection.toMarkdown("Point Projet")
        assertTrue(markdown.contains("# Point Projet"))
        assertTrue(markdown.contains("**Thomas**"))
        assertTrue(markdown.contains("Bonjour à tous."))
    }
}
