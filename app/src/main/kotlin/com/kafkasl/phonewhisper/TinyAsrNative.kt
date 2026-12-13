package com.kafkasl.phonewhisper

import java.io.Closeable

/** Synchronized Kotlin facade over the tinyasr native models and sessions. */
class TinyAsrNative private constructor(
    private var modelsHandle: Long,
    private val bindings: Bindings,
) : Closeable {
    class Session internal constructor(
        private var handle: Long,
        private val bindings: Bindings,
    ) : Closeable {
        fun push(samples: FloatArray): String = synchronized(this) {
            require(samples.isNotEmpty()) { "samples must not be empty" }
            withOpenHandle { bindings.push(it, samples) }
        }

        fun finish(): String = synchronized(this) {
            withOpenHandle { bindings.finish(it) }
        }

        override fun close() {
            synchronized(this) {
                if (handle == 0L) return
                val openHandle = handle
                handle = 0L
                bindings.freeSession(openHandle)
            }
        }

        private fun <T> withOpenHandle(block: (Long) -> T): T {
            check(handle != 0L) { "TinyAsrNative session is closed" }
            return block(handle)
        }
    }

    fun openSession(
        language: String,
        beam: Int = 4,
        lowCpu: Boolean = false,
    ): Session = synchronized(this) {
        check(modelsHandle != 0L) { "TinyAsrNative models are closed" }
        val sessionHandle = bindings.beginSession(modelsHandle, language, beam, lowCpu)
        check(sessionHandle != 0L) { "TinyASR failed to create a session" }
        Session(sessionHandle, bindings)
    }

    override fun close() {
        synchronized(this) {
            if (modelsHandle == 0L) return
            val openHandle = modelsHandle
            modelsHandle = 0L
            bindings.close(openHandle)
        }
    }

    internal interface Bindings {
        fun open(asrPath: String, vadPath: String, paraPath: String?): Long
        fun beginSession(modelsHandle: Long, language: String, beam: Int, lowCpu: Boolean): Long
        fun push(sessionHandle: Long, samples: FloatArray): String
        fun finish(sessionHandle: Long): String
        fun freeSession(sessionHandle: Long)
        fun close(modelsHandle: Long)
    }

    private object JniBindings : Bindings {
        init {
            System.loadLibrary("tinyasr_jni")
        }

        external override fun open(asrPath: String, vadPath: String, paraPath: String?): Long
        external override fun beginSession(
            modelsHandle: Long,
            language: String,
            beam: Int,
            lowCpu: Boolean,
        ): Long
        external override fun push(sessionHandle: Long, samples: FloatArray): String
        external override fun finish(sessionHandle: Long): String
        external override fun freeSession(sessionHandle: Long)
        external override fun close(modelsHandle: Long)
    }

    companion object {
        fun open(asrPath: String, vadPath: String, paraPath: String?): TinyAsrNative {
            require(asrPath.isNotBlank()) { "asrPath must not be blank" }
            require(vadPath.isNotBlank()) { "vadPath must not be blank" }

            val modelsHandle = JniBindings.open(asrPath, vadPath, paraPath)
            check(modelsHandle != 0L) { "TinyASR failed to open its models" }
            return TinyAsrNative(modelsHandle, JniBindings)
        }

        internal fun forTesting(modelsHandle: Long, bindings: Bindings): TinyAsrNative {
            require(modelsHandle != 0L) { "modelsHandle must not be zero" }
            return TinyAsrNative(modelsHandle, bindings)
        }
    }
}

class TinyAsrNativeException(message: String) : IllegalStateException(message)
