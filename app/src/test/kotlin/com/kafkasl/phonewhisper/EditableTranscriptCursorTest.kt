package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test

class EditableTranscriptCursorTest {
    @Test fun `anchoring mid-text inserts dictated words at cursor with clean spacing and advances caret`() {
        val buffer = EditableTranscript()
        buffer.update("Bonjour tout le monde.")
        // Place cursor right after "Bonjour" (offset 7)
        buffer.setInsertionAnchor(7)
        assertTrue(buffer.isAnchoredMidText())

        val result = buffer.updateWithCaret("Bonjour tout le monde. très cher")
        assertEquals("Bonjour très cher tout le monde.", result.text)
        assertEquals("Bonjour très cher".length, result.caretOffset)
    }

    @Test fun `mid-text insertion does not insert extra space before closing punctuation`() {
        val buffer = EditableTranscript()
        buffer.update("Bonjour, merci.")
        // Place cursor right before ',' (offset 7)
        buffer.setInsertionAnchor(7)

        val result = buffer.updateWithCaret("Bonjour, merci. Marie")
        assertEquals("Bonjour Marie, merci.", result.text)
        assertEquals("Bonjour Marie".length, result.caretOffset)
    }

    @Test fun `mid-text live ASR revisions revise only the anchored segment without corrupting surrounding text`() {
        val buffer = EditableTranscript()
        buffer.update("Début fin.")
        buffer.setInsertionAnchor(5) // after "Début"

        val first = buffer.updateWithCaret("Début fin. milieu un")
        assertEquals("Début milieu un fin.", first.text)

        val revised = buffer.updateWithCaret("Début fin. milieu deux")
        assertEquals("Début milieu deux fin.", revised.text)
        assertEquals("Début milieu deux".length, revised.caretOffset)

        val finalRes = buffer.resolveFinal("Début fin. milieu deux trois")
        assertEquals("Début milieu deux trois fin.", finalRes)
    }

    @Test fun `moving cursor to a second location freezes previous segment and starts new anchor`() {
        val buffer = EditableTranscript()
        buffer.update("Un deux trois.")
        buffer.setInsertionAnchor(2) // after "Un"
        buffer.updateWithCaret("Un deux trois. virgule")
        assertEquals("Un virgule deux trois.", buffer.update("Un deux trois. virgule"))

        // Now move cursor after "deux" (in "Un virgule deux trois.", offset 15)
        buffer.setInsertionAnchor(15)
        val second = buffer.updateWithCaret("Un deux trois. virgule et")
        assertEquals("Un virgule deux et trois.", second.text)
        assertEquals("Un virgule deux et".length, second.caretOffset)
    }

    @Test fun `moveAnchorToEnd freezes current segment and resumes appending at end`() {
        val buffer = EditableTranscript()
        buffer.update("Premier bloc. Deuxième bloc.")
        buffer.setInsertionAnchor(13) // after "Premier bloc."
        val mid = buffer.updateWithCaret("Premier bloc. Deuxième bloc. ajout")
        assertEquals("Premier bloc. Ajout Deuxième bloc.", mid.text)

        buffer.moveAnchorToEnd()
        assertFalse(buffer.isAnchoredMidText())
        val end = buffer.updateWithCaret("Premier bloc. Deuxième bloc. ajout suite finale")
        assertEquals("Premier bloc. Ajout Deuxième bloc. Suite finale", end.text)
        assertEquals(end.text.length, end.caretOffset)
    }

    @Test fun `edit with explicit caretOffset anchors subsequent speech at edited caret`() {
        val buffer = EditableTranscript()
        buffer.update("Salut monde")
        buffer.edit("Salut cher monde", caretOffset = 10) // after "Salut cher"
        assertTrue(buffer.isAnchoredMidText())

        val next = buffer.updateWithCaret("Salut monde ami")
        assertEquals("Salut cher ami monde", next.text)
        assertEquals("Salut cher ami".length, next.caretOffset)
    }
}
