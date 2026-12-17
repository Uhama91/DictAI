package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test

class TranscriptFollowStateTest {
    @Test fun readingAndCorrectingResumesFollowingAfterThreeSecondsWhenKeyboardClosed() {
        val state = TranscriptFollowState()
        state.userInteraction(1000)
        state.transcriptChanged()
        assertFalse(state.ready(3999, false, false, false, editing = false))
        assertTrue(state.ready(4000, false, false, false, editing = false))
    }

    @Test fun newRecognitionFollowsWithoutDependingOnEditorFocus() {
        val state = TranscriptFollowState()
        state.transcriptChanged()
        assertTrue(state.ready(0, false, false, false))
        state.followed()
        assertTrue(state.following)
        assertFalse(state.pending)
    }

    @Test fun typingSelectionAndTouchKeepViewportUntilThreeSecondsSettled() {
        val state = TranscriptFollowState()
        state.userInteraction(1000)
        state.transcriptChanged()
        assertFalse(state.ready(3999, false, false, false))
        assertFalse(state.ready(4000, true, false, false))
        assertFalse(state.ready(4000, false, true, false))
        assertTrue(state.ready(4000, false, false, true))
        assertTrue(state.ready(4000, false, false, false))
        state.followed()
        state.userInteraction(5000)
        assertFalse(state.following)
        assertFalse(state.ready(9000, false, false, false)) // no new text: do not jump from the edit.
    }

    @Test fun editingModeSuspendsAutoFollowEvenAfterTimeout() {
        val state = TranscriptFollowState()
        state.userInteraction(1000)
        state.transcriptChanged()

        assertFalse(state.ready(10000, false, false, false, editing = true))
        assertTrue(state.ready(10000, false, false, false, editing = false))
    }

    @Test fun aNewDictationDoesNotInheritOldEditingOrScrollRequests() {
        val state = TranscriptFollowState()
        state.userInteraction(2000); state.transcriptChanged(); state.reset()
        assertFalse(state.pending)
        state.transcriptChanged()
        assertTrue(state.ready(2001, false, false, false))
    }
}
