package ca.gureet.rustauto.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PictureSettingsTest {
    private val car = VideoGeometry.fromHeadUnit(1280, 720, 0, 120, 160)

    @Test
    fun `nothing set leaves the head unit's picture alone`() {
        assertSame(car, PictureSettings().applyTo(car))
    }

    @Test
    fun `edges come off the shown area, not the whole frame`() {
        val content = PictureSettings(left = 10, top = 5, right = 20, bottom = 0).applyTo(car).content
        assertEquals(PixelRect(left = 128, top = 90, width = 1280 - 128 - 256, height = 600 - 30), content)
    }

    @Test
    fun `a bigger scale raises the density`() {
        val bigger = PictureSettings(scale = 150).applyTo(car)
        assertEquals(240, bigger.dpi)
        assertEquals(car.content, bigger.content)
    }

    @Test
    fun `half of the screen always stays in use`() {
        val content = PictureSettings(left = 90, top = 40, right = 40, bottom = 40).applyTo(car).content
        assertEquals(640, content.width)
        assertEquals(300, content.height)
    }

    @Test
    fun `saved settings read back, and anything else is the whole screen`() {
        val settings = PictureSettings(1, 2, 3, 4, 110)
        assertEquals(settings, PictureSettings.decode(settings.encode()))
        assertEquals(PictureSettings(), PictureSettings.decode(null))
        assertEquals(PictureSettings(), PictureSettings.decode("1,2,x,4,100"))
    }
}
