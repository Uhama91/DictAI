package com.kafkasl.phonewhisper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.regex.Pattern

class CloudMeetingSTT(
    private val client: OkHttpClient = OkHttpClient.Builder().build(),
    private val endpoint: String = "https://openrouter.ai/api/v1/chat/completions",
    private val model: String = "google/gemini-2.5-flash-lite",
) {
    suspend fun transcribeChunk(
        chunk: AudioChunk,
        anchorCache: SpeakerAnchorCache,
        apiKey: String,
    ): List<SpeakerTurn> = withContext(Dispatchers.IO) {
        val (combinedPcm, _) = anchorCache.buildPrefixedAudio(chunk.pcmData)
        val wavBytes = pcmToWav(combinedPcm)
        val base64Audio = Base64.getEncoder().encodeToString(wavBytes)

        val payload = JSONObject().apply {
            put("model", model)
            val messages = JSONArray()
            val userMsg = JSONObject().apply {
                put("role", "user")
                val content = JSONArray()
                content.put(JSONObject().apply {
                    put("type", "text")
                    put(
                        "text",
                        "Transcris fidèlement tout cet enregistrement en français en attribuant chaque prise de parole au bon locuteur avec les balises <spk:0>, <spk:1>, <spk:2>, etc. selon l'ordre d'apparition de chaque voix. N'invente aucun texte."
                    )
                })
                content.put(JSONObject().apply {
                    put("type", "input_audio")
                    put("input_audio", JSONObject().apply {
                        put("data", base64Audio)
                        put("format", "wav")
                    })
                })
                put("content", content)
            }
            messages.put(userMsg)
            put("messages", messages)
        }

        val request = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .addHeader("HTTP-Referer", "https://dictai.uhama.fr")
            .addHeader("X-Title", "DictAI-Meeting")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val response = client.newCall(request).execute()
        if (!response.isSuccessful) {
            throw IllegalStateException("Erreur API CloudMeetingSTT: ${response.code} ${response.message}")
        }
        val bodyString = response.body?.string() ?: ""
        val json = JSONObject(bodyString)
        val rawContent = json.getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")

        val turns = parseSpeakerTurns(rawContent, chunk.startMs)

        // Enregistrer les nouveaux locuteurs dans l'ancre si pas encore présents
        for (turn in turns) {
            if (turn.speakerIndex >= anchorCache.knownSpeakersCount) {
                anchorCache.registerSpeakerAnchor(turn.speakerIndex, chunk.pcmData)
            }
        }

        turns
    }

    fun parseSpeakerTurns(rawResponse: String, startTimestampMs: Long): List<SpeakerTurn> {
        val turns = mutableListOf<SpeakerTurn>()
        // Pattern: <spk:X>(corps de texte) suivi de </spk:X> ou d'une autre balise <spk:
        val regex = Pattern.compile("<spk:(\\d+)>(.*?)(?:</spk:\\1>|(?=<spk:\\d+>)|$)", Pattern.DOTALL)
        val matcher = regex.matcher(rawResponse)

        var offsetMs = 0L
        while (matcher.find()) {
            val spkIndex = matcher.group(1)?.toIntOrNull() ?: continue
            val text = matcher.group(2)?.trim() ?: continue
            if (text.isNotEmpty()) {
                turns.add(
                    SpeakerTurn(
                        speakerIndex = spkIndex,
                        text = text,
                        timestampMs = startTimestampMs + offsetMs,
                    )
                )
                offsetMs += 2000L // espacement temporel estimé entre répliques
            }
        }
        return turns
    }

    private fun pcmToWav(pcmData: ByteArray, sampleRate: Int = 16000): ByteArray {
        val totalAudioLen = pcmData.size.toLong()
        val totalDataLen = totalAudioLen + 36
        val channels = 1
        val byteRate = 16 * sampleRate * channels / 8

        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte(); header[5] = (totalDataLen shr 8 and 0xff).toByte()
        header[6] = (totalDataLen shr 16 and 0xff).toByte(); header[7] = (totalDataLen shr 24 and 0xff).toByte()
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0 // PCM chunk size
        header[20] = 1; header[21] = 0 // format = 1 (PCM)
        header[22] = channels.toByte(); header[23] = 0
        header[24] = (sampleRate and 0xff).toByte(); header[25] = (sampleRate shr 8 and 0xff).toByte()
        header[26] = (sampleRate shr 16 and 0xff).toByte(); header[27] = (sampleRate shr 24 and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte(); header[29] = (byteRate shr 8 and 0xff).toByte()
        header[30] = (byteRate shr 16 and 0xff).toByte(); header[31] = (byteRate shr 24 and 0xff).toByte()
        header[32] = (channels * 2).toByte(); header[33] = 0 // block align
        header[34] = 16; header[35] = 0 // bits per sample
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        header[40] = (totalAudioLen and 0xff).toByte(); header[41] = (totalAudioLen shr 8 and 0xff).toByte()
        header[42] = (totalAudioLen shr 16 and 0xff).toByte(); header[43] = (totalAudioLen shr 24 and 0xff).toByte()

        val wavStream = ByteArrayOutputStream()
        wavStream.write(header)
        wavStream.write(pcmData)
        return wavStream.toByteArray()
    }
}
