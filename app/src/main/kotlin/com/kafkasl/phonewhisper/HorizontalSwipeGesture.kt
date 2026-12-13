package com.kafkasl.phonewhisper

import kotlin.math.abs

/** A horizontal pull selects on release, without a speed requirement. */
internal class HorizontalSwipeGesture(
    private val touchSlop: Float,
    private val minDistance: Float,
    private val direction: Direction = Direction.LEFT,
) {
    enum class Direction { LEFT, RIGHT }
    private var eligible = false
    private fun distance(dx: Float): Float = if (direction == Direction.LEFT) -dx else dx

    fun begin(enabled: Boolean) {
        eligible = enabled
    }

    fun cancel() { eligible = false }

    fun move(dx: Float, dy: Float) {
        // Never steal a drag which first went sideways or in the opposite direction.
        if (abs(dx) + abs(dy) > touchSlop && distance(dx) < 2 * abs(dy)) eligible = false
    }

    fun progress(dx: Float, dy: Float): Float {
        move(dx, dy)
        return if (eligible) (distance(dx) / minDistance).coerceIn(0f, 1f) else 0f
    }

    fun release(dx: Float, dy: Float): Boolean {
        move(dx, dy)
        val select = eligible && distance(dx) >= minDistance && distance(dx) >= 2 * abs(dy)
        cancel()
        return select
    }
}
