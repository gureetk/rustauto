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
    fun nothingToShowHasNoCard() {
        val layout = OverlayLayout.place(8, 8, 400, 472, 1f, OverlayParts(guidance = false), scale = 1f)
        assertNull(layout.turnCard)
        assertNull(layout.eta)
        assertTrue(layout.cards.isEmpty())
    }

    @Test
    fun theLanesAndTabHangOffTheTurnCardAndTheTripStandsAtTheFoot() {
        val layout = OverlayLayout.place(12, 12, 400, 472, 1f, everything, scale = 1f)
        assertEquals(PixelRect(12, 12, 280, 112), layout.turnCard)
        assertEquals(PixelRect(12, 124, 280, 48), layout.lanes)
        assertEquals(PixelRect(12, 12, 280, 160), layout.card)
        assertEquals(PixelRect(12, 172, 280, 40), layout.nextStrip)
        assertEquals(PixelRect(12, 404, 280, 68), layout.eta)
        // Two cards, with the map between them.
        assertEquals(listOf(PixelRect(12, 12, 280, 200), layout.eta), layout.cards)
        assertNull(layout.end)
    }

    @Test
    fun endGoesFirstOnTheTripCard() {
        val layout = OverlayLayout.place(12, 12, 400, 472, 1f, everything.copy(end = true), scale = 1f)
        assertEquals(PixelRect(12, 404, 68, 68), layout.end)
    }

    @Test
    fun theDashboardCanAskForAWiderCard() {
        val layout = OverlayLayout.place(12, 12, 400, 472, 1f, everything, scale = 1f, widthDp = 300f)
        assertEquals(300, layout.eta!!.width)
        assertEquals(300, layout.turnCard!!.width)
    }

    @Test
    fun theTripCardAloneCanBeNarrower() {
        val layout = OverlayLayout.place(12, 12, 400, 472, 1f, everything, scale = 1f, tripMaxWidth = 240)
        assertEquals(PixelRect(12, 404, 240, 68), layout.eta)
        assertEquals(280, layout.turnCard!!.width)
    }

    @Test
    fun compactCardIsSmallerEverywhere() {
        val layout = OverlayLayout.place(12, 12, 400, 472, 1f, everything, scale = OverlayLayout.COMPACT_SCALE)
        assertEquals(PixelRect(12, 12, 238, 95), layout.turnCard)
        assertEquals(238, layout.eta!!.width)
        assertEquals(0.85f * 26f, layout.px(OverlayLayout.DISTANCE_TEXT_DP), 0.001f)
    }

    @Test
    fun cardsKeepTheirPhysicalSizeOnDenseScreens() {
        val layout = OverlayLayout.place(18, 18, 1000, 700, 1.5f, everything, scale = 1f)
        assertEquals(PixelRect(18, 18, 420, 168), layout.turnCard)
        assertEquals(420, layout.eta!!.width)
    }

    @Test
    fun narrowMapsLimitTheWidth() {
        val layout = OverlayLayout.place(8, 8, 200, 472, 1f, everything, scale = OverlayLayout.COMPACT_SCALE)
        assertEquals(200, layout.eta!!.width)
        assertEquals(200, layout.turnCard!!.width)
    }

    @Test
    fun shortMapsDropLanesThenNextStepBeforeTheTrip() {
        val noLanes = OverlayLayout.place(12, 12, 400, 250, 1f, everything, scale = 1f)
        assertNull(noLanes.lanes)
        assertNotNull(noLanes.nextStrip)
        assertEquals(PixelRect(12, 182, 280, 68), noLanes.eta)
        assertEquals(164, noLanes.guide!!.bottom)

        val noNext = OverlayLayout.place(12, 12, 400, 210, 1f, everything, scale = 1f)
        assertNull(noNext.lanes)
        assertNull(noNext.nextStrip)
        assertEquals(PixelRect(12, 142, 280, 68), noNext.eta)

        val turnOnly = OverlayLayout.place(12, 12, 400, 140, 1f, everything, scale = 1f)
        assertNotNull(turnOnly.turnCard)
        assertNull(turnOnly.eta)
        assertEquals(listOf(PixelRect(12, 12, 280, 112)), turnOnly.cards)
    }

    @Test
    fun etaAloneStandsAtTheFootToo() {
        val layout = OverlayLayout.place(12, 12, 400, 472, 1f, OverlayParts(guidance = false, eta = true), scale = 1f)
        assertNull(layout.turnCard)
        assertNull(layout.card)
        assertEquals(PixelRect(12, 404, 280, 68), layout.eta)
        assertEquals(listOf(layout.eta), layout.cards)
    }
}
