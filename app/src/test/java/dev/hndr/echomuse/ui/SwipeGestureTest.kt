package dev.hndr.echomuse.ui

import dev.hndr.echomuse.ui.SwipeGesture.Phase
import org.junit.Assert.*
import org.junit.Test

// Positions are relative to the 420 px card, so a switch needs more than 105 px.
class SwipeGestureTest {
    private val gesture = SwipeGesture(8f).apply { down(210f, 210f) }

    private fun move(dx: Float, dy: Float = 0f, others: Boolean = true) =
        gesture.move(210f + dx, 210f + dy) { others }

    @Test fun smallMovementStaysATap() {
        move(5f, 5f)
        assertEquals(Phase.TAP, gesture.phase)
        assertFalse(gesture.switches(420))
    }

    @Test fun movementThatIsNoSwipeStillEndsTheTap() {
        move(-40f, -45f)
        assertEquals(Phase.MOVED, gesture.phase)
        // Straightening out turns it into a swipe; returning never restores the tap.
        move(-120f, -45f)
        assertEquals(Phase.SWIPE, gesture.phase)
        move(0f)
        assertEquals(Phase.SWIPE, gesture.phase)
        assertFalse(gesture.switches(420))
    }

    @Test fun aSingleAccountNeverSwipesOrTapsAfterMoving() {
        move(140f, others = false)
        assertEquals(Phase.MOVED, gesture.phase)
        assertFalse(gesture.switches(420))
    }

    @Test fun theLiftedPositionDecides() {
        move(-120f)
        move(-90f)
        assertFalse(gesture.switches(420))
        move(-100f)
        move(-120f)
        assertTrue(gesture.switches(420))
        // No move event arrived between down and up.
        gesture.down(210f, 210f)
        move(-130f)
        assertTrue(gesture.switches(420))
    }

    @Test fun directionFollowsTheFinger() {
        val asked = mutableListOf<Boolean>()
        gesture.move(100f, 210f) { asked.add(it) }
        gesture.down(210f, 210f)
        gesture.move(320f, 210f) { asked.add(it) }
        assertEquals(listOf(true, false), asked)
    }

    @Test fun aSecondFingerEndsTheGestureUntilTheNextTouch() {
        gesture.down(130f, 210f)
        gesture.secondFinger()
        gesture.move(311f, 210f) { true }
        assertEquals(Phase.IGNORED, gesture.phase)
        assertFalse(gesture.switches(420))
        gesture.down(210f, 210f)
        assertEquals(Phase.TAP, gesture.phase)
    }
}
