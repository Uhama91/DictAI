package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test

class HorizontalSwipeGestureTest {
    private fun gesture(
        enabled: Boolean = true,
        direction: HorizontalSwipeGesture.Direction = HorizontalSwipeGesture.Direction.LEFT,
    ) = HorizontalSwipeGesture(8f, 36f, direction).apply { begin(enabled) }

    @Test fun `leftward pull selects only once on release and defaults to LEFT`() {
        val implicit = HorizontalSwipeGesture(8f, 36f).apply { begin(true) }
        assertTrue(implicit.release(-70f, 2f))

        val gesture = gesture()
        gesture.move(-15f, 2f)
        gesture.move(-40f, 5f)
        assertTrue(gesture.release(-45f, 5f))
        assertFalse(gesture.release(-45f, 5f))
    }

    @Test fun `rightward pull selects for RIGHT and rejects leftward`() {
        val gesture = gesture(direction = HorizontalSwipeGesture.Direction.RIGHT)
        assertTrue(gesture.release(50f, 3f))
        gesture.begin(true)
        assertFalse(gesture.release(-50f, 3f))
        assertFalse(gesture(direction = HorizontalSwipeGesture.Direction.RIGHT).release(-50f, 3f))
    }

    @Test fun `leftward gesture rejects rightward and vertical drags`() {
        assertFalse(gesture().release(60f, 0f))
        assertFalse(gesture().release(0f, -70f))
        assertFalse(gesture().release(0f, 70f))
    }

    @Test fun `preview follows pull and retract`() {
        val gesture = gesture()
        assertEquals(0.5f, gesture.progress(-18f, 0f), 0.001f)
        assertEquals(1f, gesture.progress(-50f, 0f), 0.001f)
        assertEquals(0.5f, gesture.progress(-18f, 0f), 0.001f)
        assertFalse(gesture.release(-18f, 0f))
    }

    @Test fun `small leftward adjustment does not select`() {
        assertFalse(gesture().release(-20f, 0f))
        assertFalse(gesture().release(-35f, 0f))
    }

    @Test fun `pull can stay at destination without expiring`() {
        val gesture = gesture()
        repeat(1000) { gesture.move(-60f, 0f) }
        assertTrue(gesture.release(-60f, 0f))
    }

    @Test fun `diagonal drags do not select`() {
        for ((dx, dy) in listOf(-70f to 60f, -70f to -60f, -36f to 36f)) {
            assertFalse(gesture().release(dx, dy))
        }
        // Exactly on the 2:1 boundary the release still requires the full distance.
        assertTrue(gesture().release(-72f, 36f))
    }

    @Test fun `redirecting vertically or rightward cannot steal a drag`() {
        for ((dx, dy) in listOf(0f to 20f, 20f to 0f, 0f to -20f)) {
            val gesture = gesture()
            gesture.move(dx, dy)
            assertFalse(gesture.release(-100f, 0f))
        }
    }

    @Test fun `initial finger jitter does not prevent a flick`() {
        val gesture = gesture()
        gesture.move(2f, 2f)
        assertTrue(gesture.release(-50f, 3f))
    }

    @Test fun `cancellation and disabled surfaces block selection`() {
        val cancelled = gesture()
        cancelled.cancel()
        assertFalse(cancelled.release(-60f, 0f))
        assertFalse(gesture(enabled = false).release(-60f, 0f))
        assertEquals(0f, gesture(enabled = false).progress(-60f, 0f), 0.001f)
    }

    @Test fun `new touch resets previous rejection`() {
        val gesture = gesture()
        gesture.move(30f, 0f)
        assertFalse(gesture.release(-60f, 0f))
        gesture.begin(true)
        assertTrue(gesture.release(-60f, 0f))
    }

    @Test fun `final coordinates suffice with sparse move events`() {
        assertTrue(gesture().release(-50f, 0f))
    }

    @Test fun `distance scales with density`() {
        for (density in listOf(1f, 2f, 3f)) {
            val gesture = HorizontalSwipeGesture(8f * density, 36f * density)
            gesture.begin(true)
            assertFalse(gesture.release(-20f * density, 0f))
            gesture.begin(true)
            assertTrue(gesture.release(-50f * density, 4f * density))
        }
    }
}
