package com.kafkasl.phonewhisper

import android.os.SystemClock
import android.view.ViewTreeObserver
import android.view.inputmethod.BaseInputConnection
import android.widget.EditText
import android.widget.ScrollView

/** Follow new speech after layout, leaving the viewport alone throughout an explicit correction. */
internal class TranscriptTailFollower(
    private val editor: EditText,
    private val scroll: ScrollView,
    private val editing: () -> Boolean = { editor.isFocused },
    private val clock: () -> Long = SystemClock::uptimeMillis,
    private val getCaretLineY: (() -> Int)? = null,
    private val enabled: () -> Boolean,
) {
    private val state = TranscriptFollowState()
    private var touching = false
    private var listening = false
    private val retry = Runnable { schedule() }
    private val beforeDraw = ViewTreeObserver.OnPreDrawListener {
        stopListening()
        if (ready()) {
            // A WRAP_CONTENT EditText inside a ScrollView must not retain its own caret scroll.
            editor.scrollTo(0, 0)
            val targetY = getTargetY()
            scroll.smoothScrollTo(0, targetY)
            state.followed()
        } else if (enabled() && state.pending) editor.postDelayed(retry, 100L)
        true
    }

    /** Following is a viewport policy; it must not move the caret while editing. */
    val followsTail: Boolean get() = enabled() && state.following

    /** Whether the viewport is currently detached from the active target (cursor line or tail). */
    val isDetachedFromTarget: Boolean get() = enabled() && state.pending && !ready()

    fun userInteraction() { state.userInteraction(clock()) }
    fun touch(active: Boolean) { touching = active; userInteraction() }
    fun changed() { state.transcriptChanged(); schedule() }
    fun resized() { if (state.following || state.pending) changed() }
    fun reset() { editor.removeCallbacks(retry); stopListening(); touching = false; state.reset() }

    /** Immediate return to the tail (↓ button): bypasses the interaction/editing suspension. */
    fun forceScrollToEnd() {
        editor.removeCallbacks(retry)
        stopListening()
        touching = false
        state.reset()
        editor.scrollTo(0, 0)
        val bottom = (editor.bottom + scroll.paddingBottom - scroll.height).coerceAtLeast(0)
        scroll.smoothScrollTo(0, bottom)
        state.followed()
    }

    private fun ready() = enabled() && state.ready(clock(), touching,
        editor.selectionStart != editor.selectionEnd, BaseInputConnection.getComposingSpanStart(editor.text) >= 0,
        editing = editing())

    private fun schedule() {
        editor.removeCallbacks(retry)
        if (!enabled() || !state.pending) return
        if (!ready()) { editor.postDelayed(retry, 100L); return }
        if (!listening) { listening = true; scroll.viewTreeObserver.addOnPreDrawListener(beforeDraw) }
        scroll.invalidate()
    }

    private fun stopListening() {
        if (listening && scroll.viewTreeObserver.isAlive) scroll.viewTreeObserver.removeOnPreDrawListener(beforeDraw)
        listening = false
    }

    private fun getTargetY(): Int {
        return (getCaretLineY?.invoke()
            ?: (editor.bottom + scroll.paddingBottom - scroll.height).coerceAtLeast(0)).coerceAtLeast(0)
    }
}