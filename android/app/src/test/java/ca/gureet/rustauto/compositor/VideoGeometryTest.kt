package ca.gureet.rustauto.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoGeometryTest {
    @Test
    fun dhuDefaultsFillTheWholeFrame() {
        val g = VideoGeometry.fromHeadUnit(800, 480, 0, 0, 160)
        assertEquals(PixelRect(0, 0, 800, 480), g.content)
        assertEquals(800, g.contentWidthDp)
        assertEquals(480, g.contentHeightDp)
    }

    @Test
    fun marginsAreSplitEvenlyAroundTheContent() {
        val g = VideoGeometry.fromHeadUnit(1280, 720, 256, 120, 160)
        assertEquals(PixelRect(128, 60, 1024, 600), g.content)
        assertEquals(1152, g.content.right)
        assertEquals(660, g.content.bottom)
    }

    @Test
    fun marginsOnOneSideMoveTheContentToTheOther() {
        val corner = VideoGeometry.fromHeadUnit(1920, 1080, 640, 280, 160, marginLeft = 0, marginTop = 0)
        assertEquals(PixelRect(0, 0, 1280, 800), corner.content)
        val offset = VideoGeometry.fromHeadUnit(1920, 1080, 640, 280, 160, marginLeft = 40, marginTop = 80)
        assertEquals(PixelRect(40, 80, 1280, 800), offset.content)
    }

    @Test
    fun contentStaysInsideTheFrame() {
        val g = VideoGeometry.fromHeadUnit(800, 480, 100, 40, 160, marginLeft = 9999, marginTop = -5)
        assertEquals(PixelRect(100, 0, 700, 440), g.content)
        assertEquals(800, g.content.right)
    }

    @Test
    fun dpSizesFollowTheHeadUnitDensity() {
        val g = VideoGeometry.fromHeadUnit(1920, 1080, 0, 0, 240)
        assertEquals(1280, g.contentWidthDp)
        assertEquals(720, g.contentHeightDp)
    }

    @Test
    fun oddMarginsAreRoundedDownToEven() {
        val g = VideoGeometry.fromHeadUnit(800, 480, 31, 7, 160)
        assertEquals(30, g.marginWidth)
        assertEquals(6, g.marginHeight)
        assertEquals(PixelRect(15, 3, 770, 474), g.content)
    }

    @Test
    fun badValuesFromTheHeadUnitAreClamped() {
        val g = VideoGeometry.fromHeadUnit(0, -5, 9999, -3, 0)
        assertEquals(VideoGeometry.MIN_SIZE, g.width)
        assertEquals(VideoGeometry.MIN_SIZE, g.height)
        assertEquals(0, g.marginWidth)
        assertEquals(0, g.marginHeight)
        assertEquals(VideoGeometry.DEFAULT_DPI, g.dpi)
    }

    @Test
    fun marginsLeaveAtLeastTheMinimumContent() {
        val g = VideoGeometry.fromHeadUnit(800, 480, 800, 470, 160)
        assertEquals(VideoGeometry.MIN_SIZE, g.content.width)
        assertEquals(VideoGeometry.MIN_SIZE, g.content.height)
    }

    @Test
    fun absurdDpiIsClamped() {
        assertEquals(640, VideoGeometry.fromHeadUnit(800, 480, 0, 0, 100_000).dpi)
        assertEquals(60, VideoGeometry.fromHeadUnit(800, 480, 0, 0, 1).dpi)
    }

    @Test
    fun rectanglesTakeTheirLeftAndTopEdgesOnly() {
        val r = PixelRect(10, 20, 30, 40)
        assertTrue(r.contains(10, 20))
        assertTrue(r.contains(39, 59))
        assertFalse(r.contains(40, 59))
        assertFalse(r.contains(39, 60))
        assertTrue(r.contains(44, 15, slop = 5))
        assertFalse(r.contains(45, 15, slop = 5))
        assertFalse(PixelRect(10, 20, 0, 40).contains(10, 20, slop = 5))
    }

    @Test
    fun theNearestCentreWins() {
        val rects = listOf(PixelRect(0, 0, 10, 10), PixelRect(12, 0, 10, 10))
        fun at(x: Int) = PixelRect.nearest(rects, x, 5, slop = 8) { it }
        assertEquals(rects[0], at(10))
        assertEquals(rects[1], at(13))
        assertNull(at(40))
    }
}
