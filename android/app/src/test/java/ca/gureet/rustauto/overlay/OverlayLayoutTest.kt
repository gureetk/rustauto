package ca.gureet.rustauto.overlay

import ca.gureet.rustauto.compositor.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayLayoutTest {
    private val everything = OverlayParts(guidance = true, next = true, lanes = true, eta = true)

    @Test
    fun nothingToShowLeavesTheWholeSurfaceClear() {
        val layout = OverlayLayout.compute(800, 480, 160, OverlayParts(guidance = false))
        assertNull(layout.turnCard)
        assertNull(layout.eta)
        assertEquals(PixelRect(0, 0, 800, 480), layout.unobstructed)
    }

    @Test
    fun dhuLandscapePutsTheCardsInALeftColumn() {
        val layout = OverlayLayout.compute(800, 480, 160, everything)
        assertEquals(PixelRect(8, 8, 288, 108), layout.turnCard)
        assertEquals(PixelRect(8, 116, 288, 40), layout.nextStrip)
        assertEquals(PixelRect(8, 156, 288, 40), layout.lanes)
        assertEquals(PixelRect(8, 408, 288, 64), layout.eta)
        // The map gets everything right of the column.
        assertEquals(PixelRect(304, 0, 496, 480), layout.unobstructed)
    }

    @Test
    fun cardsKeepTheirPhysicalSizeOnDenseScreens() {
        val layout = OverlayLayout.compute(1920, 720, 240, everything)
        // 360 dp column at 1.5 px/dp, 8 dp margins.
        assertEquals(PixelRect(12, 12, 540, 162), layout.turnCard)
        assertEquals(PixelRect(564, 0, 1356, 720), layout.unobstructed)
    }

    @Test
    fun theColumnNeverTakesMoreThanAboutHalfOfANarrowScreen() {
        val layout = OverlayLayout.compute(800, 480, 240, everything)
        val card = layout.turnCard
        assertNotNull(card)
        assertEquals(330, card!!.width)
        assertEquals(354, layout.unobstructed.left)
    }

    @Test
    fun shortScreensDropLanesThenNextStepBeforeTheEta() {
        val layout = OverlayLayout.compute(800, 320, 240, everything)
        assertNotNull(layout.turnCard)
        assertNull(layout.lanes)
        assertNull(layout.nextStrip)
        assertNotNull(layout.eta)
    }

    @Test
    fun veryShortScreensKeepOnlyTheTurnCard() {
        val layout = OverlayLayout.compute(800, 240, 240, everything)
        assertNotNull(layout.turnCard)
        assertNull(layout.nextStrip)
        assertNull(layout.lanes)
        assertNull(layout.eta)
    }

    @Test
    fun portraitStacksCardsTopAndBottom() {
        val layout = OverlayLayout.compute(720, 1280, 240, OverlayParts(guidance = true, next = true, eta = true))
        assertEquals(PixelRect(12, 12, 696, 162), layout.turnCard)
        assertEquals(PixelRect(12, 174, 696, 60), layout.nextStrip)
        assertNull(layout.lanes)
        assertEquals(PixelRect(12, 1172, 696, 96), layout.eta)
        assertEquals(PixelRect(0, 246, 720, 914), layout.unobstructed)
    }

    @Test
    fun etaAloneStillReservesTheColumn() {
        val layout = OverlayLayout.compute(800, 480, 160, OverlayParts(guidance = false, eta = true))
        assertNull(layout.turnCard)
        assertEquals(PixelRect(8, 408, 288, 64), layout.eta)
        assertEquals(PixelRect(304, 0, 496, 480), layout.unobstructed)
    }

    @Test
    fun tinySurfacesDoNotProduceEmptyAreas() {
        val layout = OverlayLayout.compute(16, 16, 640, everything)
        assertTrue(layout.unobstructed.width >= 1)
        assertTrue(layout.unobstructed.height >= 1)
    }
}
