package com.kafkasl.phonewhisper

import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

data class AudioChunk(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val pcmData: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as AudioChunk
        return index == other.index && startMs == other.startMs && endMs == other.endMs
    }

    override fun hashCode(): Int = index.hashCode()
}

class AudioChunker(
    val minDurationMs: Long = 10000L,
    val maxDurationMs: Long = 14000L,
    private val sampleRate: Int = 16000,
    private val silenceRmsThreshold: Float = 250f,
    private val minSilenceDurationMs: Long = 200L,
) {
    private val bytesPerMillisecond = (sampleRate * 2) / 1000 // 32 octets/ms en 16-bit mono
    private val minBytes = minDurationMs * bytesPerMillisecond
    private val maxBytes = maxDurationMs * bytesPerMillisecond
    private val minSilenceBytes = minSilenceDurationMs * bytesPerMillisecond

    private val accumulator = ByteArrayOutputStream()
    private var chunkIndexCounter = 0
    private var totalBytesProcessed = 0L
    private var consecutiveSilenceBytes = 0L

    var currentAmplitudeRms: Float = 0f
        private set

    @Synchronized
    fun appendPcm(buffer: ByteArray, offset: Int, length: Int): List<AudioChunk> {
        if (length <= 0) return emptyList()

        val chunks = mutableListOf<AudioChunk>()
        var readIndex = offset
        var remaining = length

        // Analyser par blocs de 100 ms (3 200 octets)
        val stepBytes = 1600 * 2

        while (remaining > 0) {
            val toProcess = minOf(remaining, stepBytes)
            val rms = calculateRms(buffer, readIndex, toProcess)
            currentAmplitudeRms = rms

            accumulator.write(buffer, readIndex, toProcess)
            totalBytesProcessed += toProcess
            readIndex += toProcess
            remaining -= toProcess

            if (rms < silenceRmsThreshold) {
                consecutiveSilenceBytes += toProcess
            } else {
                consecutiveSilenceBytes = 0L
            }

            val currentAccSize = accumulator.size().toLong()
            val reachedMin = currentAccSize >= minBytes
            val detectedSilence = consecutiveSilenceBytes >= minSilenceBytes
            val reachedMax = currentAccSize >= maxBytes

            if ((reachedMin && detectedSilence) || reachedMax) {
                val chunkData = accumulator.toByteArray()
                accumulator.reset()
                consecutiveSilenceBytes = 0L

                val chunkDurationMs = chunkData.size / bytesPerMillisecond
                val startMs = (chunkIndexCounter * minDurationMs)
                val endMs = startMs + chunkDurationMs

                chunks.add(
                    AudioChunk(
                        index = chunkIndexCounter++,
                        startMs = startMs,
                        endMs = endMs,
                        pcmData = chunkData,
                    )
                )
            }
        }
        return chunks
    }

    @Synchronized
    fun flush(): AudioChunk? {
        if (accumulator.size() == 0) return null
        val chunkData = accumulator.toByteArray()
        accumulator.reset()
        val chunkDurationMs = chunkData.size / bytesPerMillisecond
        val startMs = (chunkIndexCounter * minDurationMs)
        return AudioChunk(
            index = chunkIndexCounter++,
            startMs = startMs,
            endMs = startMs + chunkDurationMs,
            pcmData = chunkData,
        )
    }

    private fun calculateRms(data: ByteArray, offset: Int, length: Int): Float {
        var sum = 0.0
        val sampleCount = length / 2
        if (sampleCount == 0) return 0f
        for (i in 0 until sampleCount) {
            val byteIndex = offset + (i * 2)
            val sample = (data[byteIndex].toInt() and 0xFF) or (data[byteIndex + 1].toInt() shl 8)
            val signed = sample.toShort()
            sum += signed * signed
        }
        return sqrt(sum / sampleCount).toFloat()
    }
}
