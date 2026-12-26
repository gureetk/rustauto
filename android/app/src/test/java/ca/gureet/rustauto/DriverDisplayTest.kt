package ca.gureet.rustauto

import ca.gureet.rustauto.compositor.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Test

class DriverDisplayTest {
    @Test
    fun theMapGoesInTheMiddleOfWhatTheCarShows() {
        assertEquals(PixelRect(600, 157, 720, 405), DriverDisplay.mapArea(PixelRect(0, 0, 1920, 720)))
        assertEquals(PixelRect(350, 137, 300, 225), DriverDisplay.mapArea(PixelRect(100, 50, 800, 400)))
    }
}
