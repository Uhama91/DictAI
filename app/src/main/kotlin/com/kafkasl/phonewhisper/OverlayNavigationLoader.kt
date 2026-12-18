package com.kafkasl.phonewhisper

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/** Generic async loader with generation-based stale-result rejection for navigation menus. */
internal class OverlayNavigationLoader(
    private val notes: TranscriptNotes? = null,
    private val meetingSessionStore: MeetingSessionStore? = null,
    private val context: Context? = null,
    private val deliver: (Runnable) -> Unit = { it.run() },
    private val ioDispatcher: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val uiDispatcher: Handler? = null,
    // Robolectric drives the real OverlayService on the test thread without idling the IO
    // dispatcher; run work + delivery inline there. Real devices always keep this async.
    private val synchronous: Boolean = false,
) {
    private val generation = AtomicInteger(0)
    private var currentJob: Job? = null

    /** Generic load for tests and simple cases. */
    fun <R> load(work: () -> R, onResult: (R) -> Unit) {
        val gen = generation.incrementAndGet()
        currentJob?.cancel()
        if (synchronous) {
            currentJob = null
            val result = work()
            if (generation.get() == gen) onResult(result)
            return
        }
        currentJob = ioDispatcher.launch {
            try {
                val result = work()
                if (generation.get() == gen) {
                    deliver(Runnable { uiDispatcher?.post { onResult(result) } ?: onResult(result) })
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Cancelled by newer load
            }
        }
    }

    /** Load notes menu data in background; callback is ignored if a newer load or cancel() occurred. */
    fun loadNotes(view: NotesView, onLoaded: (NotesMenuSnapshot) -> Unit) {
        val gen = generation.incrementAndGet()
        currentJob?.cancel()
        if (synchronous) {
            currentJob = null
            val snapshot = buildNotesSnapshot(view)
            if (generation.get() == gen) onLoaded(snapshot)
            return
        }
        currentJob = ioDispatcher.launch {
            try {
                val snapshot = buildNotesSnapshot(view)
                if (generation.get() == gen) {
                    deliver(Runnable { uiDispatcher?.post { onLoaded(snapshot) } ?: onLoaded(snapshot) })
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Cancelled by newer load
            }
        }
    }

    private fun buildNotesSnapshot(view: NotesView): NotesMenuSnapshot {
        val folders = notes?.folders() ?: emptyList()
        val allNotes = notes?.all() ?: emptyList()
        // Single-pass count by folder to avoid N+1
        val countsByFolder = countByFolder(allNotes)
        val unfiledNotes = allNotes.filter { it.folderId == null }
        val folderSummaries = folders.map { folder ->
            FolderSummary(folder.id, folder.name, countsByFolder[folder.id] ?: 0)
        }
        return NotesMenuSnapshot(
            actualView = view,
            folders = folderSummaries,
            notes = when (view) {
                is NotesView.Folder -> allNotes.filter { it.folderId == view.id }
                is NotesView.Unfiled -> unfiledNotes
                else -> allNotes
            },
            unfiledCount = unfiledNotes.size,
            hasAnyNotes = allNotes.isNotEmpty(),
        )
    }

    /** Load quick format data (LFM status + recovered meeting checkpoint) in background. */
    fun loadQuickFormat(onLoaded: (QuickFormatSnapshot) -> Unit) {
        val gen = generation.incrementAndGet()
        currentJob?.cancel()
        if (synchronous) {
            currentJob = null
            val snapshot = buildQuickFormatSnapshot()
            if (generation.get() == gen) onLoaded(snapshot)
            return
        }
        currentJob = ioDispatcher.launch {
            try {
                val snapshot = buildQuickFormatSnapshot()
                if (generation.get() == gen) {
                    deliver(Runnable { uiDispatcher?.post { onLoaded(snapshot) } ?: onLoaded(snapshot) })
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Cancelled by newer load
            }
        }
    }

    private fun buildQuickFormatSnapshot(): QuickFormatSnapshot {
        val lfmInstalled = context?.let { LfmFormatEngine.isModelInstalled(it) } ?: false
        val recovered = meetingSessionStore?.let { runCatching { it.loadActiveDraft() }.getOrNull() }
        return QuickFormatSnapshot(lfmInstalled, recovered)
    }

    /** Cancel any pending load and increment generation to invalidate in-flight results. */
    fun cancel() {
        currentJob?.cancel()
        currentJob = null
        generation.incrementAndGet()
    }

    /** Close the loader and release resources. */
    fun close() {
        cancel()
        ioDispatcher.coroutineContext.cancel()
    }

    companion object {
        /** Compute folder counts in a single pass over notes (no N+1). */
        fun countByFolder(notes: List<TranscriptNote>): Map<String?, Int> =
            notes.groupBy { it.folderId }.mapValues { (_, v) -> v.size }
    }

    /** Snapshot for the notes menu: folders + counts in one pass, plus notes and unfiled count. */
    data class NotesMenuSnapshot(
        val actualView: NotesView,
        val folders: List<FolderSummary>,
        val notes: List<TranscriptNote>,
        val unfiledCount: Int,
        val hasAnyNotes: Boolean,
    )

    /** Snapshot for the quick format menu: LFM installed status and recovered meeting checkpoint. */
    data class QuickFormatSnapshot(
        val lfmInstalled: Boolean,
        val recoveredMeeting: MeetingCheckpoint?,
    )

    sealed class NotesView {
        data object Root : NotesView()
        data object Unfiled : NotesView()
        data class Folder(val id: String) : NotesView()
    }

    data class FolderSummary(val id: String, val name: String, val count: Int)
}
