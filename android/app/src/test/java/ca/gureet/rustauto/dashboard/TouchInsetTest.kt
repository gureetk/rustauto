package ca.gureet.rustauto.dashboard

import org.junit.Assert.assertEquals
import org.junit.Test

/** Touches on a picture that the settings move away from the edges of the car's screen. */
class TouchInsetTest {
    /** An 800x480 frame, all of it shown, with the picture 80 in and 40 down and 640x400. */
    private fun mapping(touchWidth: Int, touchHeight: Int) = TouchMapping().apply {
        this.touchWidth = touchWidth
        this.touchHeight = touchHeight
        setVideoFrame(800, 480, 0, 0, 800, 480)
        setPicture(80, 40, inset = true)
    }

    @Test
    fun `touches count from the picture's corner`() {
        val touch = mapping(800, 480)
        assertEquals(0, touch.mapX(80, 640))
        assertEquals(0, touch.mapY(40, 400))
        assertEquals(320, touch.mapX(400, 640))
        assertEquals(-80, touch.mapX(0, 640))
    }

    @Test
    fun `a touch screen of another size is scaled to the screen, not the picture`() {
        val touch = mapping(1600, 960)
        assertEquals(320, touch.mapX(800, 640))
        assertEquals(200, touch.mapY(480, 400))
    }
}
