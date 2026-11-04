package com.kafkasl.phonewhisper

import java.io.ByteArrayOutputStream
import java.util.Arrays

class SpeakerAnchorCache(
    private val sampleRate: Int = 16000,
    private val anchorDurationMs: Long = 2500L,
    private val maxSpeakers: Int = 8,
) {
    private val bytesPerAnchor = ((sampleRate * 2) / 1000 * anchorDurationMs).toInt() // 80 000 octets
    private val anchors = mutableMapOf<Int, ByteArray>()

    val knownSpeakersCount: Int
        @Synchronized get() = anchors.size

    @Synchronized
    fun registerSpeakerAnchor(speakerIndex: Int, pcmSource: ByteArray) {
        if (speakerIndex < 0 || speakerIndex >= maxSpeakers) return
        if (anchors.containsKey(speakerIndex)) return

        val extracted = if (pcmSource.size >= bytesPerAnchor) {
            pcmSource.copyOfRange(0, bytesPerAnchor)
        } else {
            // Compléter avec du silence si l'intervention était plus courte
            val padded = ByteArray(bytesPerAnchor)
            System.arraycopy(pcmSource, 0, padded, 0, pcmSource.size)
            padded
        }
        anchors[speakerIndex] = extracted
    }

    @Synchronized
    fun buildPrefixedAudio(freshChunkPcm: ByteArray): Pair<ByteArray, Long> {
        if (anchors.isEmpty()) {
            return Pair(freshChunkPcm, 0L)
        }

        val out = ByteArrayOutputStream()
        val sortedKeys = anchors.keys.sorted()
        for (key in sortedKeys) {
            out.write(anchors[key]!!)
        }
        val anchorDurationTotalMs = sortedKeys.size * anchorDurationMs
        out.write(freshChunkPcm)
        return Pair(out.toByteArray(), anchorDurationTotalMs)
    }

    @Synchronized
    fun clear() {
        for (arr in anchors.values) {
            Arrays.fill(arr, 0.toByte())
        }
        anchors.clear()
    }
}
