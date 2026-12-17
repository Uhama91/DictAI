package com.kafkasl.phonewhisper

import android.app.Activity
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ScrollView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal class FluidityHostActivity : Activity()

@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OverlayFluidityBehaviorTest {
    @Test fun verticalScrollDragDoesNotAcquireWindowOrBeginEditing() {
        val activity = Robolectric.buildActivity(FluidityHostActivity::class.java).setup().get()
        var acquiredCount = 0
        var caretTargetCalls = 0
        val editor = OverlayTranscriptEditor(activity).apply {
            setText("Ligne 1\nLigne 2\nLigne 3\nLigne 4\nLigne 5\nLigne 6\nLigne 7\nLigne 8")
            acquireWindow = { acquiredCount++ }
            onCaretTargeted = { caretTargetCalls++ }
        }
        val scroll = ScrollView(activity).apply { addView(editor) }
        activity.setContentView(scroll)
        scroll.measure(
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
        )
        scroll.layout(0, 0, 300, 120)

        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        val t0 = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 50f, 80f, 0)
        val move = MotionEvent.obtain(t0, t0 + 40, MotionEvent.ACTION_MOVE, 50f, 80f - (slop * 3f), 0)
        val up = MotionEvent.obtain(t0, t0 + 80, MotionEvent.ACTION_UP, 50f, 80f - (slop * 3f), 0)
        try {
            editor.onTouchEvent(down)
            assertEquals("ACTION_DOWN must not steal window focus before tap confirmation", 0, acquiredCount)
            assertFalse("ACTION_DOWN must not enter editing mode before tap confirmation", editor.isEditing)
            editor.onTouchEvent(move)
            editor.onTouchEvent(up)
            assertEquals("Vertical scroll drag must not acquire window focus", 0, acquiredCount)
            assertFalse("Vertical scroll drag must not start editing", editor.isEditing)
            assertEquals("Vertical scroll drag must not retarget caret", 0, caretTargetCalls)
        } finally {
            down.recycle(); move.recycle(); up.recycle()
        }
    }

    @Test fun shortTapAcquiresWindowEntersEditingAndTargetsCaret() {
        val activity = Robolectric.buildActivity(FluidityHostActivity::class.java).setup().get()
        var acquiredCount = 0
        val targetedOffsets = mutableListOf<Int>()
        val editor = OverlayTranscriptEditor(activity).apply {
            setText("Bonjour tout le monde")
            acquireWindow = { acquiredCount++ }
            onCaretTargeted = { targetedOffsets.add(it) }
        }
        activity.setContentView(editor)
        editor.measure(
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY),
        )
        editor.layout(0, 0, 300, 100)

        val t0 = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 40f, 20f, 0)
        val up = MotionEvent.obtain(t0, t0 + 50, MotionEvent.ACTION_UP, 41f, 20f, 0)
        try {
            editor.onTouchEvent(down)
            editor.onTouchEvent(up)
            assertTrue("Short tap must acquire window focus", acquiredCount >= 1)
            assertTrue("Short tap must enter editing mode", editor.isEditing)
            assertEquals("Short tap must notify caret target once", 1, targetedOffsets.size)
        } finally {
            down.recycle(); up.recycle()
        }
    }
}
