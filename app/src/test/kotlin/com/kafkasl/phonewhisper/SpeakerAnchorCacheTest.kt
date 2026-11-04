package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test

class SpeakerAnchorCacheTest {
    @Test
    fun testBuildPrefixedAudioWithAnchors() {
        val cache = SpeakerAnchorCache(sampleRate = 16000, anchorDurationMs = 2500L)
        // 2.5 secondes = 80 000 octets
        val anchor0 = ByteArray(80000) { 1 }
        val anchor1 = ByteArray(80000) { 2 }
        val freshAudio = ByteArray(320000) { 9 } // 10s

        // 1. Sans locuteurs connus : préfixe vide
        val (audio0, duration0) = cache.buildPrefixedAudio(freshAudio)
        assertEquals(0L, duration0)
        assertEquals(320000, audio0.size)

        // 2. Enregistrer Locuteur 0
        cache.registerSpeakerAnchor(0, anchor0)
        assertEquals(1, cache.knownSpeakersCount)

        val (audio1, duration1) = cache.buildPrefixedAudio(freshAudio)
        assertEquals(2500L, duration1)
        assertEquals(80000 + 320000, audio1.size)
        // Vérifier que le début est l'ancre du locuteur 0
        assertEquals(1.toByte(), audio1[0])

        // 3. Enregistrer Locuteur 1
        cache.registerSpeakerAnchor(1, anchor1)
        assertEquals(2, cache.knownSpeakersCount)

        val (audio2, duration2) = cache.buildPrefixedAudio(freshAudio)
        assertEquals(5000L, duration2)
        assertEquals(80000 + 80000 + 320000, audio2.size)
        // Les 80000 premiers octets sont 1, les 80000 suivants sont 2, la suite est 9
        assertEquals(1.toByte(), audio2[0])
        assertEquals(2.toByte(), audio2[80000])
        assertEquals(9.toByte(), audio2[160000])
    }

    @Test
    fun testAnchorCacheCapsAtEightSpeakers() {
        val cache = SpeakerAnchorCache()
        val dummy = ByteArray(80000) { 1 }
        for (i in 0 until 10) {
            cache.registerSpeakerAnchor(i, dummy)
        }
        assertEquals("Le cache ne doit pas dépasser 8 locuteurs", 8, cache.knownSpeakersCount)
    }
}
