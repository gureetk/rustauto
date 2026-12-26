package ca.gureet.rustauto.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapSourceTest {
    @Test
    fun aMapTooNarrowForItsClearAreaIsCopiedAtFullWidth() {
        // A Volvo's main screen and the middle of its driver display.
        val crop = MapSource.cropFor(768, 730, PixelRect(0, 0, 768, 554), 720, 405)
        assertEquals(PixelRect(0, 61, 768, 432), crop)
    }

    @Test
    fun aSmallClearAreaIsCopiedPixelForPixelAroundItsMiddle() {
        val crop = MapSource.cropFor(1920, 1080, PixelRect(1000, 300, 400, 300), 720, 405)
        assertEquals(PixelRect(840, 248, 720, 405), crop)
    }

    @Test
    fun aBigClearAreaIsShrunkToFit() {
        val crop = MapSource.cropFor(1920, 1080, PixelRect(0, 0, 1440, 810), 720, 405)
        assertEquals(PixelRect(0, 0, 1440, 810), crop)
    }

    @Test
    fun theCropStaysInsideTheMap() {
        for (clear in listOf(PixelRect(0, 0, 10, 10), PixelRect(758, 720, 10, 10), PixelRect(0, 0, 768, 730))) {
            for ((w, h) in listOf(720 to 405, 100 to 2000, 3000 to 50, 1 to 1)) {
                val crop = MapSource.cropFor(768, 730, clear, w, h)
                assertTrue("$crop", crop.left >= 0 && crop.top >= 0 && crop.right <= 768 && crop.bottom <= 730)
                assertTrue("$crop", crop.width > 0 && crop.height > 0)
            }
        }
    }
}
