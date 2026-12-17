package ca.gureet.rustauto.overlay

import ca.gureet.rustauto.compositor.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class OverlayLayoutTest {
    private val everything = OverlayParts(guidance = true, next = true, lanes = true, eta = true)

    @Test
    fun nothingToShowHasNoCard() {
        val layout = OverlayLayout.stack(8, 8, 400, 472, 1f, OverlayParts(guidance = false), scale = 1f)
        assertNull(layout.turnCard)
        assertNull(layout.eta)
        assertNull(layout.bounds)
    }

    @Test
    fun stacksTurnThenLanesAndEtaAsOneCard() {
        val layout = OverlayLayout.stack(12, 12, 400, 472, 1f, everything, scale = 1f)
        // 8 dp inside the card, 4 dp between the blocks.
        assertEquals(PixelRect(20, 20, 264, 108), layout.turnCard)
        assertEquals(PixelRect(20, 132, 264, 48), layout.nextStrip)
        assertEquals(PixelRect(20, 184, 264, 48), layout.lanes)
        assertEquals(PixelRect(20, 236, 264, 60), layout.eta)
        assertEquals(PixelRect(12, 12, 280, 292), layout.bounds)
    }

    @Test
    fun theDashboardCanAskForAWiderCard() {
        val layout = OverlayLayout.stack(12, 12, 400, 472, 1f, everything, scale = 1f, widthDp = 300f)
        assertEquals(300, layout.bounds!!.width)
        assertEquals(284, layout.turnCard!!.width)
    }

    @Test
    fun compactCardIsSmallerEverywhere() {
        val layout = OverlayLayout.stack(12, 12, 400, 472, 1f, everything, scale = OverlayLayout.COMPACT_SCALE)
        assertEquals(PixelRect(19, 19, 224, 92), layout.turnCard)
        assertEquals(PixelRect(19, 114, 224, 41), layout.nextStrip)
        assertEquals(238, layout.bounds!!.width)
        assertEquals(0.85f * 40f, layout.px(OverlayLayout.DISTANCE_TEXT_DP), 0.001f)
    }

    @Test
    fun cardsKeepTheirPhysicalSizeOnDenseScreens() {
        val layout = OverlayLayout.stack(18, 18, 1000, 700, 1.5f, everything, scale = 1f)
        assertEquals(PixelRect(30, 30, 396, 162), layout.turnCard)
        assertEquals(420, layout.bounds!!.width)
    }

    @Test
    fun narrowMapsLimitTheWidth() {
        val layout = OverlayLayout.stack(8, 8, 200, 472, 1f, everything, scale = OverlayLayout.COMPACT_SCALE)
        assertEquals(200, layout.bounds!!.width)
        assertEquals(186, layout.turnCard!!.width)
    }

    @Test
    fun shortMapsDropLanesThenNextStepBeforeTheEta() {
        val noLanes = OverlayLayout.stack(12, 12, 400, 260, 1f, everything, scale = 1f)
        assertNull(noLanes.lanes)
        assertNotNull(noLanes.nextStrip)
        assertNotNull(noLanes.eta)
        assertEquals(252, noLanes.bounds!!.bottom)

        val noNext = OverlayLayout.stack(12, 12, 400, 210, 1f, everything, scale = 1f)
        assertNull(noNext.lanes)
        assertNull(noNext.nextStrip)
        assertEquals(PixelRect(20, 132, 264, 60), noNext.eta)

        val turnOnly = OverlayLayout.stack(12, 12, 400, 140, 1f, everything, scale = 1f)
        assertNotNull(turnOnly.turnCard)
        assertNull(turnOnly.eta)
        assertEquals(PixelRect(12, 12, 280, 124), turnOnly.bounds)
    }

    @Test
    fun etaAloneIsACardOfItsOwn() {
        val layout = OverlayLayout.stack(12, 12, 400, 472, 1f, OverlayParts(guidance = false, eta = true), scale = 1f)
        assertNull(layout.turnCard)
        assertEquals(PixelRect(20, 20, 264, 60), layout.eta)
        assertEquals(PixelRect(12, 12, 280, 76), layout.bounds)
    }
}
