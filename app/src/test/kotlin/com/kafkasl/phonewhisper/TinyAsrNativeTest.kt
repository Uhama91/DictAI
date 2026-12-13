package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TinyAsrNativeTest {

    @Test
    fun closing_models_twice_frees_once_and_blocks_new_sessions() {
        val bindings = FakeBindings()
        val native = TinyAsrNative.forTesting(modelsHandle = 11L, bindings = bindings)

        native.close()
        native.close()

        assertEquals(listOf(11L), bindings.closedModels)
        assertThrows(IllegalStateException::class.java) { native.openSession("fr") }
    }

    @Test
    fun session_forwards_language_beam_lowCpu_push_and_finish_and_closes_idempotently() {
        val bindings = FakeBindings()
        val native = TinyAsrNative.forTesting(modelsHandle = 11L, bindings = bindings)

        val session = native.openSession(language = "fr", beam = 4, lowCpu = false)
        assertEquals(listOf(Triple("fr", 4, false)), bindings.begunSessions)

        val pushed = session.push(floatArrayOf(0.1f, -0.2f))
        assertEquals("""[{"type":"partial","open":[],"tail":[{"text":"test","start":0.0,"end":0.2}]}]""", pushed)

        assertThrows(IllegalArgumentException::class.java) { session.push(FloatArray(0)) }

        val finished = session.finish()
        assertEquals("""[{"type":"commit","words":[{"text":"Test.","start":0.0,"end":0.3}]}]""", finished)

        session.close()
        session.close()
        assertEquals(listOf(101L), bindings.freedSessions)
        assertThrows(IllegalStateException::class.java) { session.push(floatArrayOf(0.1f)) }
        assertThrows(IllegalStateException::class.java) { session.finish() }

        // Parent models handle remains reusable for a subsequent session.
        val second = native.openSession(language = "fr", beam = 4, lowCpu = false)
        second.close()
        assertEquals(listOf(101L, 102L), bindings.freedSessions)
    }

    private class FakeBindings : TinyAsrNative.Bindings {
        val closedModels = mutableListOf<Long>()
        val freedSessions = mutableListOf<Long>()
        val begunSessions = mutableListOf<Triple<String, Int, Boolean>>()
        private var nextSession = 101L

        override fun open(asrPath: String, vadPath: String, paraPath: String?): Long = 11L

        override fun beginSession(modelsHandle: Long, language: String, beam: Int, lowCpu: Boolean): Long {
            begunSessions += Triple(language, beam, lowCpu)
            return nextSession++
        }

        override fun push(sessionHandle: Long, samples: FloatArray): String =
            """[{"type":"partial","open":[],"tail":[{"text":"test","start":0.0,"end":0.2}]}]"""

        override fun finish(sessionHandle: Long): String =
            """[{"type":"commit","words":[{"text":"Test.","start":0.0,"end":0.3}]}]"""

        override fun freeSession(sessionHandle: Long) {
            freedSessions += sessionHandle
        }

        override fun close(modelsHandle: Long) {
            closedModels += modelsHandle
        }
    }
}
