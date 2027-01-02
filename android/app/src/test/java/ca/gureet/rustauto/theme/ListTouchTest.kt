package ca.gureet.rustauto.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListTouchTest {
    /** Frames that run when the test says so. */
    private class FakeFrames : Frames {
        var time = 0L
        var waiting: Runnable? = null

        override fun now(): Long = time

        override fun next(step: Runnable) {
            waiting = step
        }

        override fun cancel(step: Runnable) {
            if (waiting === step) waiting = null
        }

        /** Runs frames until nothing waits for one, and returns how many. */
        fun runAll(): Int {
            var count = 0
            while (count < 1_000) {
                val step = waiting ?: return count
                waiting = null
                time += DragScroll.FRAME_MS
                step.run()
                count++
            }
            return count
        }
    }

    private val frames = FakeFrames()
    private var max: Int? = 1_000
    private var layouts = 0
    private val touch: ListTouch<String> = ListTouch(frames, maxScroll = { max }, onScroll = { layouts++ })

    private fun press(y: Int, target: String?, scrolls: Boolean = true) = touch.press(y, frames.time, target, scrolls)
    private fun drag(y: Int, target: String?) = touch.drag(y, frames.time, 1f, target)
    private fun release(target: String?) = touch.release(frames.time, 1f, target)

    /** A quick flick up the screen: 200 pixels in 40 ms, then lets go. */
    private fun flick() {
        press(400, "row")
        for (y in listOf(350, 300, 250, 200)) {
            frames.time += 10
            assertTrue(drag(y, "row"))
        }
        assertNull(release("row"))
    }

    @Test
    fun pressAndReleaseOnTheSameTargetIsATap() {
        press(100, "row")
        assertEquals("row", touch.pressed)
        // Within the slop: still a tap.
        assertFalse(drag(104, "row"))
        assertEquals("row", release("row"))
        assertNull(touch.pressed)
        assertNull(frames.waiting)
    }

    @Test
    fun slidingOffATargetCancelsTheTap() {
        // Nothing to scroll, so a drag just moves the finger off.
        max = 0
        press(100, "row")
        assertFalse(drag(180, "other"))
        assertNull(touch.pressed)
        // Coming back doesn't bring it back.
        assertFalse(drag(100, "row"))
        assertNull(release("row"))
    }

    @Test
    fun pressOnNothingIsNotATap() {
        press(100, null)
        assertNull(release(null))
    }

    @Test
    fun draggingALongListScrollsIt() {
        press(300, "row")
        assertFalse(drag(296, "row"))
        assertTrue(drag(270, "row"))
        assertNull(touch.pressed)
        // From where it crossed the 8 pixel slop, so the list doesn't jump.
        assertEquals(22, touch.offset)
        assertTrue(drag(250, "row"))
        assertEquals(42, touch.offset)
        assertNull(release("row"))
    }

    @Test
    fun aDragOutsideTheListDoesNotScroll() {
        press(300, "button", scrolls = false)
        assertFalse(drag(200, "row"))
        assertEquals(0, touch.offset)
        assertNull(release("row"))
        assertNull(frames.waiting)
    }

    @Test
    fun aFlickKeepsTheListGliding() {
        flick()
        val lifted = touch.offset
        assertTrue(frames.runAll() > 5)
        assertTrue("glided from $lifted to ${touch.offset}", touch.offset > lifted + 100)
        assertTrue(layouts > 5)
        assertNull(frames.waiting)
    }

    @Test
    fun aFlickStopsAtTheEndOfTheList() {
        max = 250
        flick()
        frames.runAll()
        assertEquals(250, touch.offset)
    }

    @Test
    fun aFingerOnAGlidingListOnlyStopsIt() {
        flick()
        press(300, "row")
        assertNull(touch.pressed)
        assertNull(frames.waiting)
        assertNull(release("row"))
        // The next one is a tap again.
        press(300, "row")
        assertEquals("row", release("row"))
    }

    @Test
    fun aButtonOutsideTheListStillWorksWhileItGlides() {
        flick()
        press(20, "back", scrolls = false)
        assertNull(frames.waiting)
        assertEquals("back", release("back"))
    }

    @Test
    fun anotherListStopsTheGlide() {
        flick()
        touch.reset()
        assertEquals(0, frames.runAll())
        assertEquals(0, touch.offset)
        touch.reset(120)
        assertEquals(120, touch.offset)
    }

    @Test
    fun aSecondFingerStopsEverything() {
        flick()
        touch.cancel()
        assertNull(frames.waiting)
        press(100, "row")
        touch.cancel()
        assertNull(release("row"))
    }

    @Test
    fun aClosedScreenEndsTheGlide() {
        flick()
        max = null
        val before = layouts
        assertEquals(1, frames.runAll())
        assertEquals(before, layouts)
    }

    @Test
    fun aShorterListKeepsTheScrollInside() {
        touch.reset(500)
        touch.clamp(200)
        assertEquals(200, touch.offset)
    }

    @Test
    fun movedTargetsLetGoOfThePress() {
        press(100, "row")
        touch.releasePressed()
        assertNull(release("row"))
    }
}
