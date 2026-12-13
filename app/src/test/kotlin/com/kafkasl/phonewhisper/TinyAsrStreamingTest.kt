package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TinyAsrStreamingTest {

    @Test
    fun supports_recognizes_catalogued_tinyasr_model() {
        val tiny = MODEL_CATALOG.single { it.runtimeType == RuntimeModelType.TINYASR }
        assertTrue(LiveStreamingTranscriber.supports(tiny.archive))
    }

    @Test
    fun streams_french_emits_live_preview_and_applies_tinypar_replace_on_finish() {
        val events = mutableListOf<String>()
        val frBindings = ScriptedTinyAsrBindings(
            tag = "fr",
            eventsLog = events,
            pushResponses = ArrayDeque(
                listOf(
                    """[{"type":"partial","open":[{"text":"Bonjour","start":0.1,"end":0.4}],"tail":[{"text":"tous","start":0.4,"end":0.6}]}]""",
                ),
            ),
            finishResponse = """[{"type":"replace","words":[{"text":"Bonjour","start":0.1,"end":0.4},{"text":"tous.","start":0.4,"end":0.6},{"text":"\n\n","start":0.6,"end":0.6,"join":true},{"text":"Suite.","start":0.7,"end":1.0}]}]""",
        )
        val transcriber = LiveStreamingTranscriber.forTestingTinyAsr(
            frModelPath = "/models/fr-de.tzf",
            enModelPath = "/models/en-es-it-pt.tzf",
            vadPath = "/models/silero_vad.onnx",
            paraPath = "/models/tinypar.tpar",
            openNative = { asrPath, vadPath, paraPath ->
                events += "open:$asrPath|$vadPath|$paraPath"
                TinyAsrNative.forTesting(1L, frBindings)
            },
        )

        val previews = mutableListOf<Pair<String, String>>()
        val session = transcriber.start(DictationLanguage.FRENCH) { committed, tentative ->
            previews += committed to tentative
        }
        session.acceptPcm16(byteArrayOf(1, 0, 2, 0), 4)
        val finalResult = session.finish(timeoutMs = 2_000)

        assertEquals(LiveStreamingTranscriber.Finalization.Success("Bonjour tous.\n\nSuite."), finalResult)
        assertEquals(listOf("" to "Bonjour tous"), previews)
        assertTrue(events.contains("open:/models/fr-de.tzf|/models/silero_vad.onnx|/models/tinypar.tpar"))
        assertTrue(events.contains("begin:fr:beam=4:lowCpu=false"))

        transcriber.close()
        assertTrue(events.contains("close:fr"))
    }

    @Test
    fun switching_french_to_english_closes_previous_model_before_loading_new_one_and_reuses_same_language() {
        val events = mutableListOf<String>()
        var nextHandle = 1L
        val transcriber = LiveStreamingTranscriber.forTestingTinyAsr(
            frModelPath = "/models/fr-de.tzf",
            enModelPath = "/models/en-es-it-pt.tzf",
            vadPath = "/models/silero_vad.onnx",
            paraPath = "/models/tinypar.tpar",
            openNative = { asrPath, _, _ ->
                val tag = if (asrPath.contains("fr-de")) "fr" else "en"
                events += "open:$tag"
                val bindings = ScriptedTinyAsrBindings(
                    tag = tag,
                    eventsLog = events,
                    pushResponses = ArrayDeque(),
                    finishResponse = """[{"type":"commit","words":[{"text":"ok-$tag","start":0.0,"end":0.2}]}]""",
                )
                TinyAsrNative.forTesting(nextHandle++, bindings)
            },
        )

        // First French dictation loads fr model.
        val s1 = transcriber.start(DictationLanguage.FRENCH) { _, _ -> }
        assertEquals(LiveStreamingTranscriber.Finalization.Success("ok-fr"), s1.finish(2_000))

        // Second French dictation reuses the resident fr model (no second open:fr).
        val s2 = transcriber.start(DictationLanguage.FRENCH) { _, _ -> }
        assertEquals(LiveStreamingTranscriber.Finalization.Success("ok-fr"), s2.finish(2_000))

        // Switching to English MUST close fr BEFORE opening en (single .tzf in RAM invariant).
        val s3 = transcriber.start(DictationLanguage.ENGLISH) { _, _ -> }
        assertEquals(LiveStreamingTranscriber.Finalization.Success("ok-en"), s3.finish(2_000))

        transcriber.close()

        val openFrIdx = events.indexOf("open:fr")
        val closeFrIdx = events.indexOf("close:fr")
        val openEnIdx = events.indexOf("open:en")
        val closeEnIdx = events.indexOf("close:en")
        assertEquals(1, events.count { it == "open:fr" })
        assertEquals(1, events.count { it == "open:en" })
        assertTrue("Expected open:fr < close:fr < open:en < close:en, got $events",
            openFrIdx in 0 until closeFrIdx && closeFrIdx < openEnIdx && openEnIdx < closeEnIdx)
    }

    @Test
    fun native_failure_surfaces_as_finalization_failure_without_throwing() {
        val transcriber = LiveStreamingTranscriber.forTestingTinyAsr(
            frModelPath = "/models/fr-de.tzf",
            enModelPath = "/models/en-es-it-pt.tzf",
            vadPath = "/models/silero_vad.onnx",
            paraPath = null,
            openNative = { _, _, _ -> throw TinyAsrNativeException("corrupt model") },
        )

        val session = transcriber.start(DictationLanguage.FRENCH) { _, _ -> }
        val result = session.finish(2_000)

        assertTrue("Expected Failure, got $result", result is LiveStreamingTranscriber.Finalization.Failure)
        transcriber.close()
    }

    private class ScriptedTinyAsrBindings(
        private val tag: String,
        private val eventsLog: MutableList<String>,
        private val pushResponses: ArrayDeque<String>,
        private val finishResponse: String,
    ) : TinyAsrNative.Bindings {
        private var nextSession = 10L

        override fun open(asrPath: String, vadPath: String, paraPath: String?): Long = 1L

        override fun beginSession(modelsHandle: Long, language: String, beam: Int, lowCpu: Boolean): Long {
            eventsLog += "begin:$language:beam=$beam:lowCpu=$lowCpu"
            return nextSession++
        }

        override fun push(sessionHandle: Long, samples: FloatArray): String =
            if (pushResponses.isEmpty()) "[]" else pushResponses.removeFirst()

        override fun finish(sessionHandle: Long): String = finishResponse

        override fun freeSession(sessionHandle: Long) {
            eventsLog += "freeSession:$tag"
        }

        override fun close(modelsHandle: Long) {
            eventsLog += "close:$tag"
        }
    }
}
