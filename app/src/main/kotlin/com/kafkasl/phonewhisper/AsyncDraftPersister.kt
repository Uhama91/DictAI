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

/**
 * Debounces draft persistence (400 ms) off the UI thread, with a guaranteed synchronous [flushNow]
 * for critical events (pause, stop, cancel, capture, destroy).
 */
internal class AsyncDraftPersister<T>(
    private val debounceMs: Long = 400L,
    private val writer: (T) -> Unit,
    private val ioDispatcher: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val uiDispatcher: Handler? = null,
) {
    private val pending = AtomicReference<T?>(null)
    private var debounceJob: Job? = null

    /** Schedule the latest payload for writing after the debounce delay. */
    fun schedule(payload: T) {
        pending.set(payload)
        scheduleDebounce()
    }

    private fun scheduleDebounce() {
        debounceJob?.cancel()
        debounceJob = ioDispatcher.launch {
            try {
                kotlinx.coroutines.delay(debounceMs)
                val payload = pending.getAndSet(null)
                payload?.let { writer(it) }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Debounced write cancelled by a newer schedule
            }
        }
    }

    /**
     * Cancel any pending write and execute the latest payload immediately on the IO dispatcher,
     * blocking until complete. If [payload] is provided, it is written instead of the pending one.
     */
    fun flushNow(payload: T? = null): T? {
        debounceJob?.cancel()
        debounceJob = null
        val toWrite = payload ?: pending.getAndSet(null)
        return toWrite?.let {
            runBlockingIO { writer(it) }
            it
        }
    }

    /** Cancel any pending write without executing it (e.g., after clearOpenDraft). */
    fun cancelPending() {
        debounceJob?.cancel()
        debounceJob = null
        pending.set(null)
    }

    /** Close the persister and release resources. */
    fun close() {
        cancelPending()
        ioDispatcher.coroutineContext.cancel()
    }

    private fun runBlockingIO(block: () -> Unit) {
        // Use a simple thread for blocking IO since we're already off the UI thread
        Thread({ block() }, "dictai-async-persister-flush").apply {
            start()
            join()
        }
    }
}