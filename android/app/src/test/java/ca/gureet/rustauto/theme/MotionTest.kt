package ca.gureet.rustauto.theme

import ca.gureet.rustauto.compositor.PixelRect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionTest {
    @After
    fun animationsBackOn() {
        Motion.reduced = false
    }

    @Test
    fun curvesRunFromZeroToOneWithoutGoingBack() {
        for (curve in listOf(Motion.STANDARD, Motion.EMPHASIZED_DECELERATE, Motion.EMPHASIZED_ACCELERATE)) {
            assertEquals(0f, curve.at(0f), 0f)
            assertEquals(1f, curve.at(1f), 0f)
            var previous = 0f
            for (i in 1..100) {
                val v = curve.at(i / 100f)
                assertTrue("monotonic at $i", v >= previous - 1e-4f)
                previous = v
            }
        }
    }

    @Test
    fun curvesMatchTheirCssShapes() {
        // Decelerate is most of the way there early; accelerate barely starts by the middle.
        assertTrue(Motion.EMPHASIZED_DECELERATE.at(0.2f) > 0.6f)
        assertTrue(Motion.EMPHASIZED_ACCELERATE.at(0.5f) < 0.2f)
        // The same values as browsers compute for the CSS curves.
        assertEquals(0.878f, Motion.STANDARD.at(0.5f), 0.002f)
        assertEquals(0.784f, Motion.EMPHASIZED_DECELERATE.at(0.2f), 0.002f)
        assertEquals(0.154f, Motion.EMPHASIZED_ACCELERATE.at(0.5f), 0.002f)
    }

    @Test
    fun appearanceComesInThenGoesOut() {
        val a = Appearance()
        assertEquals(0f, a.value(0), 0f)
        assertFalse(a.running(0))
        a.show(1_000)
        assertTrue(a.shown)
        assertEquals(0f, a.value(1_000), 0f)
        assertTrue(a.running(1_150))
        assertTrue(a.value(1_150) > 0.5f)
        // Sliding up from 24 dp toward 0.
        assertTrue(a.slideDp(1_000) > 23f)
        assertEquals(1f, a.value(1_300), 0f)
        assertFalse(a.running(1_300))
        assertEquals(0f, a.slideDp(1_300), 0f)
        // Showing again does nothing.
        a.show(1_400)
        assertFalse(a.running(1_400))

        a.hide(2_000)
        assertFalse(a.shown)
        assertTrue(a.running(2_100))
        assertEquals(0f, a.value(2_200), 0f)
        assertFalse(a.running(2_200))
    }

    @Test
    fun turningAroundStartsFromWhereItIs() {
        val a = Appearance()
        a.show(0)
        val midway = a.value(100)
        a.hide(100)
        assertEquals(midway, a.value(100), 0.001f)
        // Going out from part way takes that part of the exit's time.
        assertTrue(a.running(101))
        val end = 100 + (Motion.EXIT_MS * midway).toLong() + 1
        assertFalse(a.running(end))
        assertEquals(0f, a.value(end), 0f)
    }

    @Test
    fun reducedMotionIsAShortFadeWithNoSlide() {
        Motion.reduced = true
        val a = Appearance()
        a.show(0)
        assertEquals(0f, a.slideDp(0), 0f)
        assertTrue(a.running(50))
        assertEquals(1f, a.value(Motion.REDUCED_MS), 0f)
        a.hide(1_000)
        assertEquals(0f, a.value(1_000 + Motion.REDUCED_MS), 0f)
    }

    @Test
    fun snapSkipsTheAnimation() {
        val a = Appearance()
        a.snap(true)
        assertEquals(1f, a.value(0), 0f)
        assertFalse(a.running(0))
        assertTrue(a.shown)
    }

    @Test
    fun appearanceCanTakeItsOwnTime() {
        val a = Appearance()
        a.show(0, ms = Motion.ZOOM_MS)
        assertTrue(a.running(Motion.ENTER_MS))
        assertFalse(a.running(Motion.ZOOM_MS))
        assertEquals(1f, a.value(Motion.ZOOM_MS), 0f)
    }

    @Test
    fun cascadeStepsTilesAndFitsInItsSpread() {
        assertEquals(0L, Motion.cascadeDelay(0, 5))
        assertEquals(Motion.CASCADE_STEP_MS, Motion.cascadeDelay(1, 5))
        assertEquals(4 * Motion.CASCADE_STEP_MS, Motion.cascadeDelay(4, 5))
        // Forty tiles squeeze into the spread.
        assertTrue(Motion.cascadeDelay(39, 40) <= Motion.CASCADE_SPREAD_MS)
        assertTrue(Motion.cascadeDelay(20, 40) > Motion.cascadeDelay(19, 40))
        assertEquals(0L, Motion.cascadeDelay(0, 1))
    }

    @Test
    fun zoomGrowsACardOutOfATile() {
        val tile = PixelRect(100, 300, 60, 60)
        val card = PixelRect(80, 12, 700, 456)
        val start = Motion.zoom(tile, card, 0f)
        // Shrunk to fit inside the tile, its centre on the tile's.
        assertEquals(60f / 700f, start.scale, 0.001f)
        assertEquals(130f - 430f, start.dx, 0.01f)
        assertEquals(330f - 240f, start.dy, 0.01f)
        val end = Motion.zoom(tile, card, 1f)
        assertEquals(1f, end.scale, 0f)
        assertEquals(0f, end.dx, 0f)
        assertEquals(0f, end.dy, 0f)
        val half = Motion.zoom(tile, card, 0.5f)
        assertEquals((start.scale + 1f) / 2f, half.scale, 0.001f)
        assertEquals(start.dx / 2f, half.dx, 0.01f)
    }

    @Test
    fun pressEasesInAndOutAndCarriesOnFromWhereItIs() {
        val p = PressMotion<Int>()
        assertEquals(0f, p.value(1, 0), 0f)
        p.set(1, 0)
        assertTrue(p.running(10))
        val partWay = p.value(1, Motion.PRESS_MS / 3)
        assertTrue(partWay > 0f && partWay < 1f)
        assertEquals(1f, p.value(1, Motion.PRESS_MS), 0f)
        assertFalse(p.running(Motion.PRESS_MS))

        // Sliding onto tile 2: tile 1 eases out while 2 eases in.
        p.set(2, 1_000)
        assertEquals(1f, p.value(1, 1_000), 0.001f)
        assertTrue(p.value(1, 1_050) < 1f)
        assertTrue(p.value(2, 1_050) > 0f)
        assertEquals(0f, p.value(1, 1_000 + Motion.RELEASE_MS), 0f)

        // Pressing 1 again mid-release starts from where it had got to, not from 0.
        p.set(null, 2_000)
        val releasing = p.value(2, 2_040)
        p.set(2, 2_040)
        assertEquals(releasing, p.value(2, 2_040), 0.001f)
    }

    @Test
    fun pressSnapsWithAnimationsOff() {
        Motion.reduced = true
        val p = PressMotion<String>()
        p.set("a", 0)
        assertEquals(1f, p.value("a", 0), 0f)
        assertFalse(p.running(0))
    }
}
