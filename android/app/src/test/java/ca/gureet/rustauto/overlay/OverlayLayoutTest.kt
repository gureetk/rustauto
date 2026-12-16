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
        val layout = OverlayLayout.stack(8, 8, 400, 472, 1f, OverlayParts(guidance = false), compact = false)
        assertNull(layout.turnCard)
        assertNull(layout.eta)
        assertNull(layout.bounds)
    }

    @Test
    fun stacksTurnThenLanesAndEtaAsOneCard() {
        val layout = OverlayLayout.stack(8, 8, 400, 472, 1f, everything, compact = false)
        assertEquals(PixelRect(8, 8, 272, 108), layout.turnCard)
        assertEquals(PixelRect(8, 116, 272, 40), layout.nextStrip)
        assertEquals(PixelRect(8, 156, 272, 40), layout.lanes)
        assertEquals(PixelRect(8, 196, 272, 40), layout.eta)
        assertEquals(PixelRect(8, 8, 272, 228), layout.bounds)
    }

    @Test
    fun compactCardIsSmallerEverywhere() {
        val layout = OverlayLayout.stack(8, 8, 400, 472, 1f, everything, compact = true)
        assertEquals(PixelRect(8, 8, 231, 92), layout.turnCard)
        assertEquals(PixelRect(8, 100, 231, 34), layout.nextStrip)
        assertEquals(PixelRect(8, 168, 231, 34), layout.eta)
        assertEquals(0.85f * 30f, layout.px(OverlayLayout.DISTANCE_TEXT_DP), 0.001f)
    }

    @Test
    fun cardsKeepTheirPhysicalSizeOnDenseScreens() {
        val layout = OverlayLayout.stack(12, 12, 1000, 700, 1.5f, everything, compact = false)
        assertEquals(PixelRect(12, 12, 408, 162), layout.turnCard)
    }

    @Test
    fun narrowMapsLimitTheWidth() {
        val layout = OverlayLayout.stack(8, 8, 200, 472, 1f, everything, compact = true)
        assertEquals(200, layout.turnCard!!.width)
    }

    @Test
    fun shortMapsDropLanesThenNextStepBeforeTheEta() {
        val noLanes = OverlayLayout.stack(8, 8, 400, 200, 1f, everything, compact = false)
        assertNull(noLanes.lanes)
        assertNotNull(noLanes.nextStrip)
        assertNotNull(noLanes.eta)

        val noNext = OverlayLayout.stack(8, 8, 400, 160, 1f, everything, compact = false)
        assertNull(noNext.lanes)
        assertNull(noNext.nextStrip)
        assertEquals(PixelRect(8, 116, 272, 40), noNext.eta)

        val turnOnly = OverlayLayout.stack(8, 8, 400, 120, 1f, everything, compact = false)
        assertNotNull(turnOnly.turnCard)
        assertNull(turnOnly.eta)
    }

    @Test
    fun etaAloneIsAStripOfItsOwn() {
        val layout = OverlayLayout.stack(8, 8, 400, 472, 1f, OverlayParts(guidance = false, eta = true), compact = false)
        assertNull(layout.turnCard)
        assertEquals(PixelRect(8, 8, 272, 40), layout.eta)
    }
}
