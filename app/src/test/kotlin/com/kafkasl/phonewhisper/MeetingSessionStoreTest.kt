package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MeetingSessionStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private fun store(root: File = temp.newFolder(), nowMs: Long = 1_000_000L): MeetingSessionStore =
        MeetingSessionStore(root, now = { nowMs })

    @Test fun atomicCheckpointRoundTripsAcrossStoreInstances() {
        val root = temp.newFolder()
        val first = MeetingSessionStore(root, now = { 1_000L })
        first.startOrResume("session-1")
        first.saveParagraphs("session-1", listOf("Alpha", "Bêta"))
        first.recordWindowSections(
            "session-1", windowFirstParagraph = 1, windowSize = 12,
            newSections = listOf(MeetingSection(1, "Ouverture")),
            processedUpTo = 10,
        )
        assertTrue(File(root, MeetingSessionStore.FILE_NAME).isFile)
        assertFalse(File(root, MeetingSessionStore.TEMP_NAME).exists())

        val reopened = MeetingSessionStore(root, now = { 2_000L })
        val draft = reopened.loadActiveDraft(nowMs = 2_000L)
        assertNotNull(draft)
        assertEquals("session-1", draft!!.sessionId)
        assertEquals(listOf("Alpha", "Bêta"), draft.paragraphs)
        assertEquals(listOf(MeetingSection(1, "Ouverture")), draft.sections)
        assertEquals(10, draft.lastSegmentedParagraph)
    }

    @Test fun startOrResumeKeepsExistingParagraphs() {
        val root = temp.newFolder()
        val store = MeetingSessionStore(root, now = { 5_000L })
        store.saveParagraphs("session-2", listOf("Contenu conservé"))
        val resumed = store.startOrResume("session-2")
        assertEquals(listOf("Contenu conservé"), resumed.paragraphs)
    }

    @Test fun recordWindowSectionsRejectsSectionsOutsideWindowAndOverlapDuplicates() {
        val root = temp.newFolder()
        val store = MeetingSessionStore(root, now = { 7_000L })
        store.saveParagraphs("session-3", (1..24).map { "Paragraphe $it" })
        store.recordWindowSections(
            "session-3", windowFirstParagraph = 1, windowSize = 12,
            newSections = listOf(MeetingSection(1, "Début"), MeetingSection(13, "Hors fenêtre")),
            processedUpTo = 10,
        )
        val afterSecondWindow = store.recordWindowSections(
            "session-3", windowFirstParagraph = 11, windowSize = 12,
            newSections = listOf(
                MeetingSection(11, "Doublon recouvrement"),
                MeetingSection(12, "Doublon recouvrement bis"),
                MeetingSection(13, "Budget"),
                MeetingSection(22, "Clôture"),
                MeetingSection(23, "Hors fenêtre"),
            ),
            processedUpTo = 20,
        )!!
        assertEquals(listOf(1, 13, 22), afterSecondWindow.sections.map { it.start })
        assertEquals(20, afterSecondWindow.lastSegmentedParagraph)
        val reopened = MeetingSessionStore(root, now = { 8_000L }).current("session-3")!!
        assertEquals(afterSecondWindow.sections, reopened.sections)
    }

    @Test fun staleDraftOfThirtyDaysIsAutoDeleted() {
        val root = temp.newFolder()
        var tick = 1_000L
        val store = MeetingSessionStore(root, now = { tick })
        store.saveParagraphs("session-4", listOf("Ancien brouillon"))
        val thirtyDaysMs = 30L * 24 * 60 * 60 * 1000
        assertNotNull(store.loadActiveDraft(nowMs = tick + thirtyDaysMs - 1))
        assertNull(store.loadActiveDraft(nowMs = tick + thirtyDaysMs))
        assertFalse(File(root, MeetingSessionStore.FILE_NAME).exists())
        tick += thirtyDaysMs
        assertNull(store.loadActiveDraft(nowMs = tick))
    }

    @Test fun clearActiveDraftRemovesCheckpointAndTemp() {
        val root = temp.newFolder()
        val store = store(root)
        store.saveParagraphs("session-5", listOf("À effacer"))
        File(root, MeetingSessionStore.TEMP_NAME).writeText("reste")
        store.clearActiveDraft()
        assertFalse(File(root, MeetingSessionStore.FILE_NAME).exists())
        assertFalse(File(root, MeetingSessionStore.TEMP_NAME).exists())
        assertNull(store.loadActiveDraft())
    }

    @Test fun emptyCheckpointIsNotAnActiveDraft() {
        val root = temp.newFolder()
        val store = store(root)
        store.startOrResume("session-6")
        assertNull(store.loadActiveDraft())
    }
}
