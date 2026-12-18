package com.kafkasl.phonewhisper

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/** Coalesces live transcription snapshots (~100 ms) off the UI thread and delivers the ready-to-render text on the UI dispatcher. */
internal class LivePreviewPipeline<R>(
    private val coalesceMs: Long = 100L,
    private val transform: (String, String) -> R,
    private val deliver: (R) -> Unit,
    private val uiDispatcher: Handler? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pending = AtomicReference<Snapshot?>(null)
    private var flushJob: Job? = null
    private val lock = Any()

    /** Submit a new snapshot; the latest snapshot wins and processing is coalesced. */
    @Synchronized
    fun submit(committed: String, tentative: String) {
        pending.set(Snapshot(committed, tentative))
        scheduleFlush()
    }

    private fun scheduleFlush() {
        synchronized(lock) { flushJob?.cancel() }
        val job = scope.launch {
            try {
                kotlinx.coroutines.delay(coalesceMs)
                val snapshot = pending.getAndSet(null)
                snapshot?.let {
                    val result = transform(it.committed, it.tentative)
                    uiDispatcher?.post { deliver(result) } ?: deliver(result)
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Coalesced flush cancelled by a newer snapshot
            }
        }
        synchronized(lock) { flushJob = job }
    }

    /** Cancel any pending coalesced work without delivering a stale snapshot. */
    @Synchronized
    fun cancel() {
        synchronized(lock) { flushJob?.cancel() }
        flushJob = null
        pending.set(null)
    }

    /** Close the pipeline and release resources. */
    @Synchronized
    fun close() {
        cancel()
        scope.coroutineContext.cancel()
    }

    private data class Snapshot(val committed: String, val tentative: String)
}