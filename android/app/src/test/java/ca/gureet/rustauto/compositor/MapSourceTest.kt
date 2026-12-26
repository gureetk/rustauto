package ca.gureet.rustauto.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapSourceTest {
    @Test
    fun theMapGrowsToFitTheCopyAroundTheMainScreensPart() {
        // A Volvo's main screen and driver display.
        val frame = MapFrame.of(768, 730, 1920, 720)
        assertEquals(MapFrame(1920, 730, PixelRect(576, 0, 768, 730)), frame)
        assertEquals(PixelRect(586, 20, 300, 200), frame.onMap(PixelRect(10, 20, 300, 200)))
    }

    @Test
    fun withoutACopyTheMainScreenShowsTheWholeMap() {
        assertEquals(MapFrame(768, 730, PixelRect(0, 0, 768, 730)), MapFrame.of(768, 730))
        assertEquals(MapFrame(1920, 1080, PixelRect(0, 0, 1920, 1080)), MapFrame.of(1920, 1080, 1920, 720))
    }

    @Test
    fun aCopyAsWideAsTheMapIsPixelForPixel() {
        val crop = MapSource.cropFor(1920, 730, PixelRect(576, 0, 768, 554), 1920, 720)
        assertEquals(PixelRect(0, 0, 1920, 720), crop)
    }

    @Test
    fun aSmallClearAreaIsCopiedPixelForPixelAroundIt() {
        // 70% down the clear area (row 510) goes 60% down the copy.
        val crop = MapSource.cropFor(1920, 1080, PixelRect(1000, 300, 400, 300), 720, 400)
        assertEquals(PixelRect(840, 270, 720, 400), crop)
    }

    @Test
    fun aBigClearAreaIsShrunkToFit() {
        val crop = MapSource.cropFor(1920, 1080, PixelRect(0, 0, 1440, 810), 720, 405)
        assertEquals(1440, crop.width)
        assertEquals(810, crop.height)
    }

    @Test
    fun aTallClearAreaKeepsTheVehicleInTheCopy() {
        val clear = PixelRect(0, 40, 1920, 1000)
        val crop = MapSource.cropFor(1920, 1080, clear, 1920, 720)
        // Vela keeps the vehicle 86% down the clear area.
        assertTrue("$crop", crop.contains(960, 40 + 860) && crop.contains(960, 40 + 500))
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
