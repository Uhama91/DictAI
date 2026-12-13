package com.kafkasl.phonewhisper

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-wide singleton owner for the isolated LFM3 llama.cpp JNI runtime.
 * All native model loading and inference run on a single daemon worker thread;
 * cancellation and unload never block the UI thread or log raw transcript content.
 */
internal object LfmFormatEngine {
    const val DEFAULT_CONTEXT_SIZE = 1024
    const val MEDIUM_CONTEXT_SIZE = 2048
    const val EXTENDED_CONTEXT_SIZE = 4096
    const val MEDIUM_CONTEXT_PROMPT_CHARS = 1_500
    const val EXTENDED_CONTEXT_PROMPT_CHARS = 4_000
    const val DEFAULT_TIMEOUT_MS = 15_000L
    const val DEFAULT_IDLE_UNLOAD_MS = 15 * 60 * 1000L

    internal fun requiredContextSizeForPrompt(promptLength: Int): Int = when {
        promptLength > EXTENDED_CONTEXT_PROMPT_CHARS -> EXTENDED_CONTEXT_SIZE
        promptLength > MEDIUM_CONTEXT_PROMPT_CHARS -> MEDIUM_CONTEXT_SIZE
        else -> DEFAULT_CONTEXT_SIZE
    }

    internal fun maxTokensForTranscript(transcriptLength: Int): Int = when {
        transcriptLength > EXTENDED_CONTEXT_PROMPT_CHARS ->
            ((transcriptLength / 2) + 256).coerceIn(256, 2048)
        transcriptLength > MEDIUM_CONTEXT_PROMPT_CHARS ->
            ((transcriptLength / 2) + 128).coerceIn(128, 1024)
        else -> ((transcriptLength / 2) + 96).coerceIn(96, 768)
    }

    private val shared = LfmFormatEngineInstance()

    fun isModelInstalled(context: Context): Boolean = shared.isModelInstalled(context)

    fun warm(context: Context) = shared.warm(context)

    fun format(
        context: Context,
        transcript: String,
        format: PostProcessingFormat,
        language: DictationLanguage,
        protectedTerms: List<String>,
        cancellation: DictationCancellationCoordinator,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): String? = shared.format(context, transcript, format, language, protectedTerms, cancellation, timeoutMs)

    fun unload() = shared.unload()

    internal fun forTesting(
        modelFileProvider: (Context) -> File?,
        nativeOpener: (File, Int, Int) -> LocalFormatNative,
        idleTimeoutMs: Long = DEFAULT_IDLE_UNLOAD_MS,
    ): LfmFormatEngineInstance = LfmFormatEngineInstance(modelFileProvider, nativeOpener, idleTimeoutMs)
}

internal class LfmFormatEngineInstance internal constructor(
    private val modelFileProvider: (Context) -> File? = { LfmModelStore(it).installedModel() },
    private val nativeOpener: (File, Int, Int) -> LocalFormatNative = { file, contextSize, threads ->
        LocalFormatNative.open(file.absolutePath, contextSize = contextSize, threads = threads)
    },
    private val idleTimeoutMs: Long = LfmFormatEngine.DEFAULT_IDLE_UNLOAD_MS,
) {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "dictai-lfm-local").apply { isDaemon = true }
    }
    private val idleScheduler = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "dictai-lfm-idle").apply { isDaemon = true }
    }

    private val epoch = AtomicLong(0L)
    private val activitySeq = AtomicLong(0L)
    private val activeNative = AtomicReference<LocalFormatNative?>(null)
    private val idleLock = Any()
    private var idleFuture: ScheduledFuture<*>? = null

    // Accessed strictly on worker.
    private var residentNative: LocalFormatNative? = null
    private var residentPath: String? = null
    private var residentContextSize: Int = 0

    fun isModelInstalled(context: Context): Boolean =
        runCatching { modelFileProvider(context.applicationContext ?: context) != null }.getOrDefault(false)

    internal fun isLoaded(): Boolean = activeNative.get() != null

    fun warm(context: Context) {
        val appContext = context.applicationContext ?: context
        val launchEpoch = epoch.get()
        worker.execute {
            if (epoch.get() != launchEpoch) return@execute
            val modelFile = runCatching { modelFileProvider(appContext) }.getOrNull() ?: return@execute
            try {
                ensureLoaded(modelFile, launchEpoch)
            } catch (_: Throwable) {
                // Warm-up failures are non-fatal; format() retries or falls back cleanly.
            } finally {
                if (epoch.get() == launchEpoch && residentNative != null) {
                    scheduleIdleUnload(launchEpoch)
                }
            }
        }
    }

    internal fun warmWithModel(modelFile: File) {
        val launchEpoch = epoch.get()
        worker.execute {
            if (epoch.get() != launchEpoch) return@execute
            try {
                ensureLoaded(modelFile, launchEpoch)
            } catch (_: Throwable) {
                // Warm-up failures are non-fatal.
            } finally {
                if (epoch.get() == launchEpoch && residentNative != null) {
                    scheduleIdleUnload(launchEpoch)
                }
            }
        }
    }

    fun format(
        context: Context,
        transcript: String,
        format: PostProcessingFormat,
        language: DictationLanguage,
        protectedTerms: List<String>,
        cancellation: DictationCancellationCoordinator,
        timeoutMs: Long = LfmFormatEngine.DEFAULT_TIMEOUT_MS,
    ): String? {
        check(!isMainThread()) { "LfmFormatEngine.format must run off the main thread" }
        if (transcript.isBlank() || timeoutMs <= 0L || cancellation.isCancelled) return null
        val appContext = context.applicationContext ?: context
        val modelFile = runCatching { modelFileProvider(appContext) }.getOrNull() ?: return null
        return formatWithModel(modelFile, transcript, format, language, protectedTerms, cancellation, timeoutMs)
    }

    internal fun formatWithModel(
        modelFile: File,
        transcript: String,
        format: PostProcessingFormat,
        language: DictationLanguage,
        protectedTerms: List<String>,
        cancellation: DictationCancellationCoordinator,
        timeoutMs: Long = LfmFormatEngine.DEFAULT_TIMEOUT_MS,
    ): String? {
        check(!isMainThread()) { "LfmFormatEngine.format must run off the main thread" }
        if (transcript.isBlank() || timeoutMs <= 0L || cancellation.isCancelled) return null
        val launchEpoch = epoch.get()
        val startedMs = elapsedRealtimeMs()
        val prompt = LfmFormattingPrompt.build(transcript, format, language, protectedTerms)
        val requiredContextSize = LfmFormatEngine.requiredContextSizeForPrompt(prompt.length)
        val maxTokens = LfmFormatEngine.maxTokensForTranscript(transcript.length)

        val inFlight = AtomicBoolean(true)
        val aborted = AtomicBoolean(false)
        val futureRef = AtomicReference<Future<*>?>(null)

        val future = worker.submit<String?> {
            try {
                if (cancellation.isCancelled || aborted.get() || epoch.get() != launchEpoch) return@submit null
                val native = ensureLoaded(modelFile, launchEpoch, requiredContextSize) ?: return@submit null
                if (cancellation.isCancelled || aborted.get() || epoch.get() != launchEpoch) return@submit null
                val remainingMs = (timeoutMs - (elapsedRealtimeMs() - startedMs)).coerceAtLeast(1L)
                val rawOutput = native.generate(
                    prompt = prompt,
                    maxTokens = maxTokens,
                    timeoutMs = remainingMs,
                    onChunk = {},
                    grammar = LfmFormattingPrompt.JSON_TEXT_GBNF,
                    isCancelled = { cancellation.isCancelled || aborted.get() || epoch.get() != launchEpoch },
                )
                if (cancellation.isCancelled || aborted.get() || epoch.get() != launchEpoch) return@submit null
                LfmFormattingPrompt.extractOutput(rawOutput, transcript, protectedTerms)
            } finally {
                if (epoch.get() == launchEpoch && residentNative != null) {
                    scheduleIdleUnload(launchEpoch)
                }
            }
        }
        futureRef.set(future)

        cancellation.onCancel {
            if (inFlight.compareAndSet(true, false)) {
                aborted.set(true)
                activeNative.get()?.cancel()
                futureRef.getAndSet(null)?.cancel(false)
            }
        }

        val result = try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            aborted.set(true)
            activeNative.get()?.cancel()
            future.cancel(false)
            logEvent("timeout", elapsedRealtimeMs() - startedMs)
            return null
        } catch (_: CancellationException) {
            aborted.set(true)
            activeNative.get()?.cancel()
            logEvent("cancelled", elapsedRealtimeMs() - startedMs)
            return null
        } catch (_: InterruptedException) {
            aborted.set(true)
            activeNative.get()?.cancel()
            future.cancel(false)
            Thread.currentThread().interrupt()
            logEvent("interrupted", elapsedRealtimeMs() - startedMs)
            return null
        } catch (_: Throwable) {
            aborted.set(true)
            logEvent("error", elapsedRealtimeMs() - startedMs)
            return null
        } finally {
            inFlight.set(false)
            futureRef.set(null)
        }

        logEvent(if (result != null) "applied" else "rejected_or_empty", elapsedRealtimeMs() - startedMs)
        return result
    }

    fun unload() {
        val nextEpoch = epoch.incrementAndGet()
        cancelIdleTimer()
        activeNative.get()?.cancel()
        worker.execute {
            if (epoch.get() >= nextEpoch) closeResident()
        }
    }

    private fun ensureLoaded(
        modelFile: File,
        expectedEpoch: Long,
        requiredContextSize: Int = LfmFormatEngine.DEFAULT_CONTEXT_SIZE,
    ): LocalFormatNative? {
        if (epoch.get() != expectedEpoch) return null
        val path = modelFile.absolutePath
        residentNative?.let { existing ->
            if (residentPath == path && residentContextSize >= requiredContextSize) return existing
            closeResident()
        }
        val threads = Runtime.getRuntime().availableProcessors().coerceAtLeast(2).coerceAtMost(4)
        val opened = nativeOpener(modelFile, requiredContextSize, threads)
        if (epoch.get() != expectedEpoch) {
            runCatching { opened.close() }
            return null
        }
        residentNative = opened
        residentPath = path
        residentContextSize = requiredContextSize
        activeNative.set(opened)
        logEvent("loaded", 0L)
        return opened
    }

    private fun closeResident() {
        val current = residentNative
        residentNative = null
        residentPath = null
        residentContextSize = 0
        activeNative.compareAndSet(current, null)
        if (current != null) {
            runCatching { current.close() }
            logEvent("unloaded", 0L)
        }
    }

    private fun scheduleIdleUnload(expectedEpoch: Long) {
        if (idleTimeoutMs <= 0L) return
        val seq = activitySeq.incrementAndGet()
        synchronized(idleLock) {
            idleFuture?.cancel(false)
            idleFuture = idleScheduler.schedule({
                if (epoch.get() == expectedEpoch && activitySeq.get() == seq) {
                    worker.execute {
                        if (epoch.get() == expectedEpoch && activitySeq.get() == seq) {
                            closeResident()
                        }
                    }
                }
            }, idleTimeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun cancelIdleTimer() {
        synchronized(idleLock) {
            idleFuture?.cancel(false)
            idleFuture = null
        }
    }

    private fun elapsedRealtimeMs(): Long = runCatching { SystemClock.elapsedRealtime() }
        .getOrElse { System.nanoTime() / 1_000_000L }

    private fun isMainThread(): Boolean = runCatching {
        Looper.myLooper() != null && Looper.myLooper() == Looper.getMainLooper()
    }.getOrDefault(false)

    private fun logEvent(outcome: String, elapsedMs: Long) {
        runCatching { Log.i(TAG, "event=lfm_local outcome=$outcome elapsed_ms=$elapsedMs") }
    }

    private companion object {
        const val TAG = "LfmFormatEngine"
    }
}
