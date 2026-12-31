package ca.gureet.rustauto.theme

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarThemeTest {
    @Test
    fun automaticFollowsTheCarThenThePhone() {
        assertTrue(CarTheme.isNight(ThemeChoice.AUTOMATIC, carNight = true, phoneNight = false))
        assertFalse(CarTheme.isNight(ThemeChoice.AUTOMATIC, carNight = false, phoneNight = true))
        // A car that never says: the phone's dark theme.
        assertTrue(CarTheme.isNight(ThemeChoice.AUTOMATIC, carNight = null, phoneNight = true))
        assertFalse(CarTheme.isNight(ThemeChoice.AUTOMATIC, carNight = null, phoneNight = false))
    }

    @Test
    fun lightAndDarkIgnoreTheCar() {
        for (car in listOf(true, false, null)) for (phone in listOf(true, false)) {
            assertFalse(CarTheme.isNight(ThemeChoice.LIGHT, car, phone))
            assertTrue(CarTheme.isNight(ThemeChoice.DARK, car, phone))
        }
    }

    @Test
    fun themesMatchTheDesignTokens() {
        assertEquals(CarTheme.NIGHT, CarTheme.of(true))
        assertEquals(CarTheme.DAY, CarTheme.of(false))
        assertEquals(0xFF2C2C30.toInt(), CarTheme.NIGHT.surfaceTonal)
        assertEquals(0xFFE9E6E1.toInt(), CarTheme.DAY.surfaceTonal)
        // Widgets are 97% opaque.
        assertEquals(0xF7, CarTheme.NIGHT.surface ushr 24)
        assertEquals(0xF7, CarTheme.DAY.surface ushr 24)
        // Vela's own turn card and "Then" tab.
        assertEquals(0xFF015F61.toInt(), CarTheme.NIGHT.turnCard)
        assertEquals(0xFF005153.toInt(), CarTheme.NIGHT.turnCardThen)
        assertEquals(0xFF00654F.toInt(), CarTheme.DAY.turnCard)
        assertEquals(0xFF005643.toInt(), CarTheme.DAY.turnCardThen)
    }
}

class BlurTest {
    @Test
    fun aFlatImageStaysTheSame() {
        val pixels = IntArray(16) { 0xFF336699.toInt() }
        Blur.boxBlur(pixels, 4, 4, radius = 2)
        assertArrayEquals(IntArray(16) { 0xFF336699.toInt() }, pixels)
    }

    @Test
    fun aBrightDotSpreadsAndStaysSymmetric() {
        val size = 9
        val pixels = IntArray(size * size) { 0xFF000000.toInt() }
        pixels[4 * size + 4] = 0xFFFFFFFF.toInt()
        Blur.boxBlur(pixels, size, size, radius = 1, passes = 1)
        fun red(x: Int, y: Int) = (pixels[y * size + x] shr 16) and 0xFF
        // A 3x3 box: the dot's 255 spreads as 255/3/3 per pixel around it.
        assertEquals(28, red(4, 4))
        assertEquals(red(3, 4), red(5, 4))
        assertEquals(red(4, 3), red(4, 5))
        assertEquals(0, red(1, 1))
        assertEquals(0xFF, pixels[0] ushr 24)
    }

    @Test
    fun badSizesAreIgnored() {
        val pixels = IntArray(4) { 7 }
        Blur.boxBlur(pixels, 0, 4, radius = 2)
        Blur.boxBlur(pixels, 4, 4, radius = 2) // too few pixels for 4x4
        assertArrayEquals(IntArray(4) { 7 }, pixels)
    }

    @Test
    fun saturationKeepsGreysAndPushesColours() {
        val pixels = intArrayOf(0xFF808080.toInt(), 0xFF806060.toInt())
        Blur.saturate(pixels, 1.5f)
        assertEquals(0xFF808080.toInt(), pixels[0])
        val r = (pixels[1] shr 16) and 0xFF
        val g = (pixels[1] shr 8) and 0xFF
        assertTrue("more red than 0x80: $r", r > 0x80)
        assertTrue("less green than 0x60: $g", g < 0x60)
        assertEquals(0xFF, pixels[1] ushr 24)
    }
}
