package jp.nuits.echomuse.ui

import kotlin.math.abs
import kotlin.math.hypot

// Tells a tap from a horizontal swipe for one touch sequence.
internal class SwipeGesture(private val slop: Float) {
    enum class Phase {
        TAP,
        MOVED, // No longer a tap; can still become a swipe.
        SWIPE,
        IGNORED, // A second finger touched; wait until every finger is up.
    }

    var phase = Phase.TAP
        private set
    var dx = 0f
        private set
    private var downX = 0f
    private var downY = 0f

    fun down(x: Float, y: Float) {
        phase = Phase.TAP
        dx = 0f
        downX = x
        downY = y
    }

    // Also call this with the position where the finger is lifted.
    fun move(x: Float, y: Float, canSwipe: (next: Boolean) -> Boolean) {
        if (phase == Phase.IGNORED) return
        dx = x - downX
        val dy = y - downY
        if (phase == Phase.TAP && hypot(dx, dy) > slop) phase = Phase.MOVED
        if (phase == Phase.MOVED && abs(dx) > slop && abs(dx) > abs(dy) && canSwipe(dx < 0)) phase = Phase.SWIPE
    }

    fun secondFinger() {
        phase = Phase.IGNORED
    }

    fun switches(width: Int) = phase == Phase.SWIPE && abs(dx) > width / 4f
}
