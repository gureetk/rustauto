package ca.gureet.rustauto.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollTest {
    private val max = 2_000

    /** A finger dragged from [fromY] to [toY] in [steps] moves of [msPerStep]. */
    private fun DragScroll.drag(fromY: Int, toY: Int, steps: Int, msPerStep: Long, startMs: Long = 0L): Long {
        press(fromY, startMs)
        var t = startMs
        for (i in 1..steps) {
            t += msPerStep
            drag(fromY + (toY - fromY) * i / steps, t, max, slop = 8)
        }
        return t
    }

    @Test
    fun aSmallMoveIsStillATap() {
        val s = DragScroll()
        s.press(300, 0)
        assertFalse(s.drag(305, 10, max, slop = 8))
        assertFalse(s.release(20, max, unit = 1f))
        assertEquals(0, s.offset)
        assertFalse(s.flinging)
    }

    @Test
    fun draggingFollowsTheFingerFromTheSlop() {
        val s = DragScroll()
        s.press(300, 0)
        assertTrue(s.drag(280, 10, max, slop = 8))
        // 20 px up, less the 8 px slop.
        assertEquals(12, s.offset)
        s.drag(200, 20, max, slop = 8)
        assertEquals(92, s.offset)
        // Back down past the top clamps at 0.
        s.drag(500, 30, max, slop = 8)
        assertEquals(0, s.offset)
    }

    @Test
    fun nothingToScrollKeepsATap() {
        val s = DragScroll()
        s.press(300, 0)
        assertFalse(s.drag(100, 10, max = 0, slop = 8))
        assertFalse(s.release(20, max = 0, unit = 1f))
    }

    @Test
    fun aQuickFlickFlingsAndSlowsToAStop() {
        val s = DragScroll()
        // 200 px up in 50 ms: 4 px/ms.
        val up = s.drag(400, 200, steps = 5, msPerStep = 10)
        val afterDrag = s.offset
        assertTrue(s.release(up, max, unit = 1f))
        assertTrue(s.flinging)
        var t = up
        var last = afterDrag
        var frames = 0
        while (s.step(t, max) && frames < 1_000) {
            assertTrue("never goes back", s.offset >= last)
            last = s.offset
            t += DragScroll.FRAME_MS
            frames++
        }
        assertFalse(s.flinging)
        // About velocity x time constant further: 4 px/ms x 325 ms = 1300 px.
        assertEquals(afterDrag + 1_300f, s.offset.toFloat(), 40f)
        assertTrue(frames in 60..200)
    }

    @Test
    fun aFingerThatStoppedBeforeLiftingDoesNotFling() {
        val s = DragScroll()
        val t = s.drag(400, 200, steps = 5, msPerStep = 10)
        // Held still for 200 ms, then lifted.
        s.drag(200, t + 200, max, slop = 8)
        assertTrue(s.release(t + 210, max, unit = 1f))
        assertFalse(s.flinging)
    }

    @Test
    fun aFlingStopsAtTheEnd() {
        val s = DragScroll()
        val up = s.drag(400, 100, steps = 3, msPerStep = 10)
        s.release(up, max = 400, unit = 1f)
        var t = up
        while (s.step(t, 400)) t += DragScroll.FRAME_MS
        assertEquals(400, s.offset)
        assertFalse(s.flinging)
    }

    @Test
    fun aFlingTowardAnEndItIsAlreadyAtDoesNotStart() {
        val s = DragScroll()
        // Dragging down at the top: nothing to scroll that way.
        val down = s.drag(100, 400, steps = 3, msPerStep = 10)
        assertEquals(0, s.offset)
        s.release(down, max, unit = 1f)
        assertFalse(s.flinging)
    }

    @Test
    fun aFingerLandingOnAMovingListCatchesItAndIsNotATap() {
        val s = DragScroll()
        val up = s.drag(400, 200, steps = 5, msPerStep = 10)
        s.release(up, max, unit = 1f)
        s.step(up + 50, max)
        val caughtAt = s.offset
        assertTrue(s.press(300, up + 50))
        assertFalse(s.flinging)
        assertFalse(s.step(up + 100, max))
        assertEquals(caughtAt, s.offset)
        // Lifting without moving is still not a tap.
        assertTrue(s.release(up + 120, max, unit = 1f))
        // The next touch is an ordinary one again.
        assertFalse(s.press(300, up + 500))
        assertFalse(s.release(up + 520, max, unit = 1f))
    }

    @Test
    fun clampKeepsTheOffsetInsideShrunkenContent() {
        val s = DragScroll()
        s.drag(1_000, 100, steps = 4, msPerStep = 100)
        assertTrue(s.offset > 500)
        s.clamp(300)
        assertEquals(300, s.offset)
        s.reset()
        assertEquals(0, s.offset)
    }
}
