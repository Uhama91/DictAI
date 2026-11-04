package com.kafkasl.phonewhisper

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeetingEndToEndTest {
    @Test
    fun testCompleteMeetingFlowSimulation() = runBlocking {
        val projection = MeetingProjection()
        val chunker = AudioChunker(minDurationMs = 1000L, maxDurationMs = 2000L)
        val anchorCache = SpeakerAnchorCache(anchorDurationMs = 500L)

        // 1. Simuler audio entrant (2s = 64000 octets à 16kHz 16-bit mono)
        val pcm = ByteArray(64000) { 1 }
        val chunks = chunker.appendPcm(pcm, 0, pcm.size)
        assertEquals(1, chunks.size)

        // 2. Simuler transcription STT
        val rawCloudResponse = "<spk:0> Bonjour je lance la séance </spk:0><spk:1> Merci, je suis là </spk:1>"
        val stt = CloudMeetingSTT()
        val turns = stt.parseSpeakerTurns(rawCloudResponse, chunks[0].startMs)
        assertEquals(2, turns.size)

        projection.appendTurns(turns)

        // 3. Simuler renommage
        projection.renameParticipant(0, "Alice")
        projection.renameParticipant(1, "Bob")

        // 4. Générer markdown
        val md = projection.toMarkdown("Sprint Review")
        assertTrue(md.contains("**Alice**"))
        assertTrue(md.contains("**Bob**"))
        assertTrue(md.contains("Bonjour je lance la séance"))
        assertTrue(md.contains("Merci, je suis là"))
    }
}
