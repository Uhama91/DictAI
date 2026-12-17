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
) {
    private val generation = AtomicInteger(0)
    private var currentJob: Job? = null

    /** Generic load for tests and simple cases. */
    fun <R> load(work: () -> R, onResult: (R) -> Unit) {
        val gen = generation.incrementAndGet()
        currentJob?.cancel()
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
        currentJob = ioDispatcher.launch {
            try {
                val folders = notes?.folders() ?: emptyList()
                val allNotes = notes?.all() ?: emptyList()
                val unfiledNotes = notes?.all(null) ?: emptyList()
                val folderSummaries = folders.map { folder ->
                    FolderSummary(folder.id, folder.name, notes?.all(folder.id)?.size ?: 0)
                }
                val snapshot = NotesMenuSnapshot(
                    actualView = view,
                    folders = folderSummaries,
                    notes = when (view) {
                        is NotesView.Folder -> notes?.all(view.id) ?: emptyList()
                        is NotesView.Unfiled -> unfiledNotes
                        else -> allNotes
                    },
                    unfiledCount = unfiledNotes.size,
                    hasAnyNotes = allNotes.isNotEmpty(),
                )
                if (generation.get() == gen) {
                    deliver(Runnable { uiDispatcher?.post { onLoaded(snapshot) } ?: onLoaded(snapshot) })
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Cancelled by newer load
            }
        }
    }

    /** Load quick format data (LFM status + recovered meeting checkpoint) in background. */
    fun loadQuickFormat(onLoaded: (QuickFormatSnapshot) -> Unit) {
        val gen = generation.incrementAndGet()
        currentJob?.cancel()
        currentJob = ioDispatcher.launch {
            try {
                val lfmInstalled = context?.let { LfmFormatEngine.isModelInstalled(it) } ?: false
                val recovered = meetingSessionStore?.let { runCatching { it.loadActiveDraft() }.getOrNull() }
                val snapshot = QuickFormatSnapshot(lfmInstalled, recovered)
                if (generation.get() == gen) {
                    deliver(Runnable { uiDispatcher?.post { onLoaded(snapshot) } ?: onLoaded(snapshot) })
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Cancelled by newer load
            }
        }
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

    /** Compute folder counts in a single pass over notes (no N+1). */
    fun countByFolder(notes: List<TranscriptNote>): Map<String?, Int> {
        return notes.groupBy { it.folderId }.mapValues { (_, v) -> v.size }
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