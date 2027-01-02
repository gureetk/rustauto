package ca.gureet.rustauto.template

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MapMoverTest {
    private val mover = MapMover()

    /** Steps every 20 ms from [from] to [to], and adds up how far the map went. */
    private fun run(from: Long, to: Long): Pair<Float, Float> {
        var x = 0f
        var y = 0f
        for (t in from + 20..to step 20) mover.step(t)?.let {
            x += it.distanceX
            y += it.distanceY
        }
        return x to y
    }

    @Test
    fun anArrowMovesTheViewItsWayForAsLongAsItsHeld() {
        // As onScroll counts: positive shows more of the map to the right and below.
        val ways = mapOf(
            PanDirection.RIGHT to (320f to 0f),
            PanDirection.LEFT to (-320f to 0f),
            PanDirection.DOWN to (0f to 320f),
            PanDirection.UP to (0f to -320f),
        )
        for ((direction, expected) in ways) {
            mover.press(direction, 1_000)
            val (x, y) = run(1_000, 2_000)
            assertEquals(expected.first, x, 20f)
            assertEquals(expected.second, y, 20f)
            assertTrue(mover.moving)
            mover.release()
            assertNull(mover.step(2_020))
            assertFalse(mover.moving)
        }
    }

    @Test
    fun aTapStillMovesTheMap() {
        mover.density = 2f
        mover.press(PanDirection.RIGHT, 0)
        run(0, 40)
        mover.release()
        assertTrue(mover.moving)
        val (x, _) = run(40, 1_000)
        assertEquals(0.31f * 320f * 2f, x, 20f)
        assertFalse(mover.moving)
    }

    @Test
    fun cancellingStopsAtOnceAndALateFrameDoesNotJump() {
        mover.press(PanDirection.DOWN, 0)
        assertEquals(32f, mover.step(5_000)!!.distanceY, 0.5f)
        mover.cancel()
        assertFalse(mover.moving)
        assertNull(mover.step(5_020))
    }
}
