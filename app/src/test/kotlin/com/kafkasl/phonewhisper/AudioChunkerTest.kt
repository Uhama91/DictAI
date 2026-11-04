package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test

class AudioChunkerTest {
    @Test
    fun testChunkerSplitsOnSilenceAfterMinDuration() {
        // 1 seconde de PCM 16kHz mono 16-bit = 32000 octets
        val oneSecVoice = ByteArray(32000) { (it % 100).toByte() }
        val oneSecSilence = ByteArray(32000) { 0 }

        val chunker = AudioChunker(minDurationMs = 10000L, maxDurationMs = 14000L)

        // Ajouter 9 secondes de voix : aucun chunk émis
        for (i in 0 until 9) {
            val chunks = chunker.appendPcm(oneSecVoice, 0, oneSecVoice.size)
            assertTrue("Aucun chunk avant minDuration", chunks.isEmpty())
        }

        // Ajouter 1 seconde de voix (total 10s) : toujours pas de chunk (voix continue)
        val chunks10 = chunker.appendPcm(oneSecVoice, 0, oneSecVoice.size)
        assertTrue("Pas de coupure sans silence", chunks10.isEmpty())

        // Ajouter 0.5s de silence : déclenchement de la coupure naturelle
        val silenceHalfSec = ByteArray(16000) { 0 }
        val chunksAfterSilence = chunker.appendPcm(silenceHalfSec, 0, silenceHalfSec.size)
        assertEquals("Un chunk doit être émis lors de la détection de silence", 1, chunksAfterSilence.size)
        assertEquals(0, chunksAfterSilence[0].index)
        assertTrue("La durée du chunk doit être d'environ 10.5s", chunksAfterSilence[0].endMs >= 10000L)
    }

    @Test
    fun testChunkerForcesCutAtMaxDuration() {
        val oneSecVoice = ByteArray(32000) { (it % 100).toByte() }
        val chunker = AudioChunker(minDurationMs = 10000L, maxDurationMs = 14000L)

        var emittedChunk: AudioChunk? = null
        for (i in 0 until 15) {
            val chunks = chunker.appendPcm(oneSecVoice, 0, oneSecVoice.size)
            if (chunks.isNotEmpty()) {
                emittedChunk = chunks[0]
                break
            }
        }
        assertNotNull("Un chunk forcé doit être émis au plus tard à maxDuration", emittedChunk)
        assertEquals(14000L, emittedChunk!!.endMs)
    }
}
