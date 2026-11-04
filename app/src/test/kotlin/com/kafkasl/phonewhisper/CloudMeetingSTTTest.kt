package com.kafkasl.phonewhisper

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CloudMeetingSTTTest {
    private lateinit var server: MockWebServer
    private lateinit var stt: CloudMeetingSTT

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        stt = CloudMeetingSTT(
            client = OkHttpClient.Builder().build(),
            endpoint = server.url("/api/v1/chat/completions").toString()
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun testParseSpeakerTurns() {
        val raw = """
            <spk:0> Bonjour à tous, ouvrons cette réunion. </spk:0>
            <spk:1> Merci Thomas. Les maquettes sont prêtes. </spk:1>
            <spk:0> Parfait, avançons.
        """.trimIndent()

        val turns = stt.parseSpeakerTurns(raw, startTimestampMs = 12000L)
        assertEquals(3, turns.size)

        assertEquals(0, turns[0].speakerIndex)
        assertEquals("Bonjour à tous, ouvrons cette réunion.", turns[0].text)

        assertEquals(1, turns[1].speakerIndex)
        assertEquals("Merci Thomas. Les maquettes sont prêtes.", turns[1].text)

        assertEquals(0, turns[2].speakerIndex)
        assertEquals("Parfait, avançons.", turns[2].text)
    }

    @Test
    fun testTranscribeChunkWithMockServer() = runBlocking {
        val mockJson = """
            {
              "choices": [
                {
                  "message": {
                    "content": "<spk:0> Bonjour </spk:0><spk:1> Salut </spk:1>"
                  }
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(mockJson))

        val chunk = AudioChunk(index = 0, startMs = 0L, endMs = 10000L, pcmData = ByteArray(32000))
        val cache = SpeakerAnchorCache()
        val turns = stt.transcribeChunk(chunk, cache, "fake-api-key")

        assertEquals(2, turns.size)
        assertEquals(0, turns[0].speakerIndex)
        assertEquals("Bonjour", turns[0].text)
        assertEquals(1, turns[1].speakerIndex)
        assertEquals("Salut", turns[1].text)
    }
}
