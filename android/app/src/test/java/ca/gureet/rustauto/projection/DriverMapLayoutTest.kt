package ca.gureet.rustauto.projection

import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.overlay.Eta
import ca.gureet.rustauto.overlay.Guidance
import ca.gureet.rustauto.overlay.ManeuverGlyph
import ca.gureet.rustauto.overlay.NavDisplay
import ca.gureet.rustauto.overlay.StepCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriverMapLayoutTest {
    /** A driver display with a gauge on each side. */
    private val covered = CoveredEdges(left = 400, top = 100, right = 400, bottom = 100)

    private val left = StepCard(image = null, ManeuverGlyph(ManeuverGlyph.Shape.ARROW, -90), "200 m", emptyList())

    @Test
    fun theVehicleStaysBetweenTheCarsGauges() {
        val layout = DriverMapLayout.of(1600, 600, covered, pill = false)
        assertEquals(PixelRect(400, 100, 800, 400), layout.clear)
        assertEquals(layout.clear, layout.map)
    }

    @Test
    fun theTripPillGetsRoomBelowTheMap() {
        val layout = DriverMapLayout.of(1600, 600, covered, pill = true)
        val pill = layout.pill(300)
        assertTrue(layout.map.bottom < pill.top)
        assertTrue(pill.bottom < layout.clear.bottom)
        assertEquals(800, pill.left + pill.width / 2)
        // Text too long for the clear area doesn't push the pill under the gauges.
        assertEquals(layout.clear.width, layout.pill(5_000).width)
    }

    @Test
    fun aCarThatSaysNothingUsefulLeavesTheWholePicture() {
        val whole = PixelRect(0, 0, 800, 480)
        assertEquals(whole, DriverMapLayout.of(800, 480, CoveredEdges(), pill = false).clear)
        assertEquals(whole, DriverMapLayout.of(800, 480, CoveredEdges(left = 700, right = 700), pill = false).clear)
    }

    @Test
    fun thePillSaysWhatTheAppGave() {
        fun text(eta: Eta?, turn: StepCard? = null) = TripPillPainter.parts(TripPill(turn, eta)).joinToString("") { it.first }
        assertEquals("200 m · 9 min · 3.9 km · 07:43", text(Eta("9 min", "3.9 km", "07:43"), left))
        assertEquals("200 m", text(null, left))
        assertEquals("9 min · 3.9 km · 07:43", text(Eta("9 min", "3.9 km", "07:43")))
        assertEquals("3.9 km", text(Eta(null, "3.9 km", " ")))
        assertEquals("", text(Eta(null, null, null)))
    }

    @Test
    fun thePillShowsTheTurnOnceTheAppHasOne() {
        fun routing(loading: Boolean) = NavDisplay(Guidance.Routing(left, null, null, loading), eta = null)
        assertEquals(TripPill(left, null), TripPill.of(routing(loading = false)))
        assertNull(TripPill.of(routing(loading = true)))
        assertNull(TripPill.of(null))
    }

    @Test
    fun theTimeKeepsTheTrafficsColourUnlessItsTooDark() {
        fun color(asked: Int) = TripPillPainter.parts(TripPill(null, Eta("9 min", null, null, timeColor = asked))).single().second
        assertEquals(0xFFFFC107.toInt(), color(0xFFFFC107.toInt()))
        assertEquals(-1, color(0xFF102010.toInt()))
    }
}
