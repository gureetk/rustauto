package ca.gureet.rustauto.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapSourceTest {
    @Test
    fun theMapGrowsToFitTheCopyAroundTheMainScreensPart() {
        val frame = MapFrame.of(800, 600, 1600, 500)
        assertEquals(MapFrame(1600, 600, PixelRect(400, 0, 800, 600)), frame)
        assertEquals(PixelRect(410, 20, 300, 200), frame.onMap(PixelRect(10, 20, 300, 200)))
    }

    @Test
    fun withoutACopyTheMainScreenShowsTheWholeMap() {
        assertEquals(MapFrame(800, 600, PixelRect(0, 0, 800, 600)), MapFrame.of(800, 600))
        assertEquals(MapFrame(1920, 1080, PixelRect(0, 0, 1920, 1080)), MapFrame.of(1920, 1080, 1600, 500))
    }

    @Test
    fun aCopyAsWideAsTheMapIsPixelForPixel() {
        val crop = MapSource.cropFor(1600, 600, PixelRect(400, 0, 800, 450), 1600, 500)
        assertEquals(PixelRect(0, 15, 1600, 500), crop)
    }

    @Test
    fun aSmallClearAreaIsCopiedPixelForPixelAroundIt() {
        // 70% down the clear area (row 510) goes 60% down the copy.
        val crop = MapSource.cropFor(1920, 1080, PixelRect(1000, 300, 400, 300), 600, 400)
        assertEquals(PixelRect(900, 270, 600, 400), crop)
    }

    @Test
    fun aBigClearAreaIsShrunkToFit() {
        val crop = MapSource.cropFor(1920, 1080, PixelRect(0, 0, 1440, 810), 640, 360)
        assertEquals(1440, crop.width)
        assertEquals(810, crop.height)
    }

    @Test
    fun aTallClearAreaKeepsTheVehicleInTheCopy() {
        val clear = PixelRect(0, 40, 1920, 1000)
        val crop = MapSource.cropFor(1920, 1080, clear, 1920, 800)
        // Vela keeps the vehicle 86% down the clear area.
        assertTrue("$crop", crop.contains(960, 40 + 860) && crop.contains(960, 40 + 500))
    }

    @Test
    fun theCropStaysInsideTheMap() {
        for (clear in listOf(PixelRect(0, 0, 10, 10), PixelRect(790, 590, 10, 10), PixelRect(0, 0, 800, 600))) {
            for ((w, h) in listOf(640 to 360, 100 to 2000, 3000 to 50, 1 to 1)) {
                val crop = MapSource.cropFor(800, 600, clear, w, h)
                assertTrue("$crop", crop.left >= 0 && crop.top >= 0 && crop.right <= 800 && crop.bottom <= 600)
                assertTrue("$crop", crop.width > 0 && crop.height > 0)
            }
        }
    }
}
