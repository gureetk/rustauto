package ca.gureet.rustauto.template

import ca.gureet.rustauto.template.MapGestures.Companion.ACTION_DRAG
import ca.gureet.rustauto.template.MapGestures.Companion.ACTION_POINTER_DOWN
import ca.gureet.rustauto.template.MapGestures.Companion.ACTION_POINTER_UP
import ca.gureet.rustauto.template.MapGestures.Companion.ACTION_PRESS
import ca.gureet.rustauto.template.MapGestures.Companion.ACTION_RELEASE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MapGesturesTest {
    private val gestures = MapGestures().apply { density = 1f }

    private fun one(x: Float, y: Float) = listOf(Finger(0, x, y))

    private fun two(x0: Float, y0: Float, x1: Float, y1: Float) = listOf(Finger(0, x0, y0), Finger(1, x1, y1))

    private fun touch(action: Int, fingers: List<Finger>, time: Long, index: Int = 0) =
        gestures.onTouch(action, index, fingers, time)

    @Test
    fun smallMovesAreNotAScroll() {
        touch(ACTION_PRESS, one(100f, 100f), 0)
        assertEquals(emptyList<MapGesture>(), touch(ACTION_DRAG, one(105f, 104f), 16))
    }

    @Test
    fun dragScrollsWithTheDistanceSinceTheFingerWentDown() {
        touch(ACTION_PRESS, one(100f, 100f), 0)
        // Past the 8 px slop: the first scroll catches up from the press, so the map stays under the finger.
        assertEquals(listOf(MapGesture.Scroll(12f, 0f)), touch(ACTION_DRAG, one(88f, 100f), 16))
        // GestureDetector's convention: previous minus current.
        assertEquals(listOf(MapGesture.Scroll(8f, -5f)), touch(ACTION_DRAG, one(80f, 105f), 32))
    }

    @Test
    fun slopScalesWithDensity() {
        gestures.density = 2f
        touch(ACTION_PRESS, one(100f, 100f), 0)
        assertEquals(emptyList<MapGesture>(), touch(ACTION_DRAG, one(88f, 100f), 16))
        assertEquals(listOf(MapGesture.Scroll(20f, 0f)), touch(ACTION_DRAG, one(80f, 100f), 32))
    }

    @Test
    fun liftingAMovingFingerFlings() {
        touch(ACTION_PRESS, one(400f, 200f), 0)
        touch(ACTION_DRAG, one(380f, 200f), 20)
        touch(ACTION_DRAG, one(360f, 200f), 40)
        touch(ACTION_DRAG, one(340f, 200f), 60)
        val out = touch(ACTION_RELEASE, one(320f, 200f), 80)
        assertEquals(MapGesture.Scroll(20f, 0f), out[0])
        val fling = out[1] as MapGesture.Fling
        // 80 px in 80 ms, to the left.
        assertEquals(-1000f, fling.velocityX, 1f)
        assertEquals(0f, fling.velocityY, 1f)
        assertEquals("drag (4 moves), fling -1000,0 px/s", gestures.lastSummary)
    }

    @Test
    fun liftingAStillFingerDoesNotFling() {
        touch(ACTION_PRESS, one(400f, 200f), 0)
        touch(ACTION_DRAG, one(360f, 200f), 20)
        // Held still for 300 ms, then lifted.
        val out = touch(ACTION_RELEASE, one(360f, 200f), 320)
        assertEquals(emptyList<MapGesture>(), out)
    }

    @Test
    fun flingSpeedIsCapped() {
        touch(ACTION_PRESS, one(800f, 200f), 0)
        touch(ACTION_DRAG, one(500f, 200f), 10)
        val fling = touch(ACTION_RELEASE, one(200f, 200f), 20).last() as MapGesture.Fling
        assertEquals(-8000f, fling.velocityX, 1f)
    }

    @Test
    fun tapIsAClickOnceTheDoubleTapTimeoutPasses() {
        touch(ACTION_PRESS, one(300f, 200f), 0)
        assertEquals(emptyList<MapGesture>(), touch(ACTION_RELEASE, one(302f, 201f), 80))
        assertTrue(gestures.tapPending)
        // A reminder that comes too early leaves it waiting.
        assertNull(gestures.confirmTap(200))
        assertEquals(MapGesture.Click(300f, 200f), gestures.confirmTap(380))
        assertFalse(gestures.tapPending)
        assertNull(gestures.confirmTap(400))
    }

    @Test
    fun doubleTapZoomsInAtTheFirstTap() {
        touch(ACTION_PRESS, one(300f, 200f), 0)
        touch(ACTION_RELEASE, one(300f, 200f), 60)
        touch(ACTION_PRESS, one(310f, 205f), 200)
        assertFalse(gestures.tapPending)
        assertEquals(listOf(MapGesture.Scale(300f, 200f, 2f)), touch(ACTION_RELEASE, one(310f, 205f), 260))
        assertFalse(gestures.tapPending)
        assertEquals("zoom x2.00", gestures.lastSummary)
    }

    @Test
    fun aTapElsewhereConfirmsTheFirstAtOnce() {
        touch(ACTION_PRESS, one(100f, 100f), 0)
        touch(ACTION_RELEASE, one(100f, 100f), 60)
        // 300 px away: not a double tap.
        assertEquals(listOf(MapGesture.Click(100f, 100f)), touch(ACTION_PRESS, one(400f, 100f), 150))
        touch(ACTION_RELEASE, one(400f, 100f), 200)
        assertTrue(gestures.tapPending)
    }

    @Test
    fun longPressIsNotATap() {
        touch(ACTION_PRESS, one(100f, 100f), 0)
        assertEquals(emptyList<MapGesture>(), touch(ACTION_RELEASE, one(100f, 100f), 700))
        assertFalse(gestures.tapPending)
    }

    @Test
    fun pinchScalesAboutTheMidpoint() {
        touch(ACTION_PRESS, one(300f, 200f), 0)
        touch(ACTION_POINTER_DOWN, two(300f, 200f, 400f, 200f), 10, index = 1)
        // Spread by 10 px: inside the 16 px span slop.
        assertEquals(emptyList<MapGesture>(), touch(ACTION_DRAG, two(295f, 200f, 405f, 200f), 20))
        // Past the slop: the scale starts here, without the slop.
        assertEquals(emptyList<MapGesture>(), touch(ACTION_DRAG, two(290f, 200f, 410f, 200f), 30))
        val out = touch(ACTION_DRAG, two(260f, 200f, 440f, 200f), 40)
        val scale = out.single() as MapGesture.Scale
        assertEquals(350f, scale.focusX, 0.01f)
        assertEquals(200f, scale.focusY, 0.01f)
        assertEquals(1.5f, scale.factor, 0.001f)
    }

    @Test
    fun twoFingersMovingTogetherScroll() {
        touch(ACTION_PRESS, one(300f, 200f), 0)
        touch(ACTION_POINTER_DOWN, two(300f, 200f, 400f, 200f), 10, index = 1)
        val out = touch(ACTION_DRAG, two(300f, 220f, 400f, 220f), 20)
        assertEquals(listOf(MapGesture.Scroll(0f, -20f)), out)
    }

    @Test
    fun liftingOneOfTwoFingersDoesNotJump() {
        touch(ACTION_PRESS, one(300f, 200f), 0)
        touch(ACTION_POINTER_DOWN, two(300f, 200f, 400f, 200f), 10, index = 1)
        touch(ACTION_DRAG, two(300f, 230f, 400f, 230f), 20)
        // The second finger lifts: the midpoint jumps from 350 to 300, which isn't a scroll.
        touch(ACTION_POINTER_UP, two(300f, 230f, 400f, 230f), 30, index = 1)
        assertEquals(listOf(MapGesture.Scroll(0f, -10f)), touch(ACTION_DRAG, one(300f, 240f), 40))
        // No fling and no tap after two fingers.
        assertEquals(emptyList<MapGesture>(), touch(ACTION_RELEASE, one(300f, 240f), 50))
        assertFalse(gestures.tapPending)
    }

    @Test
    fun touchesWithoutAPressAreIgnored() {
        assertEquals(emptyList<MapGesture>(), touch(ACTION_DRAG, one(100f, 100f), 0))
        assertEquals(emptyList<MapGesture>(), touch(ACTION_RELEASE, one(100f, 100f), 10))
        assertFalse(gestures.tapPending)
    }

    @Test
    fun cancelForgetsAWaitingTap() {
        touch(ACTION_PRESS, one(100f, 100f), 0)
        touch(ACTION_RELEASE, one(100f, 100f), 50)
        gestures.cancel()
        assertNull(gestures.confirmTap(1000))
    }
}
