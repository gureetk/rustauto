package ca.gureet.rustauto.projection

import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.overlay.Eta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriverMapLayoutTest {
    /** A Volvo's driver display. */
    private val covered = CoveredEdges(left = 600, top = 160, right = 600, bottom = 155)

    @Test
    fun theVehicleStaysBetweenTheCarsGauges() {
        val layout = DriverMapLayout.of(1920, 720, covered, pill = false)
        assertEquals(PixelRect(600, 160, 720, 405), layout.clear)
        assertEquals(layout.clear, layout.map)
    }

    @Test
    fun theArrivalPillGetsRoomBelowTheMap() {
        val layout = DriverMapLayout.of(1920, 720, covered, pill = true)
        val pill = layout.pill(300)
        assertTrue(layout.map.bottom < pill.top)
        assertTrue(pill.bottom < layout.clear.bottom)
        assertEquals(960, pill.left + pill.width / 2)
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
        fun text(eta: Eta) = ArrivalPillPainter.parts(eta).joinToString("") { it.first }
        assertEquals("9 min · 3.9 km · 07:43", text(Eta("9 min", "3.9 km", "07:43")))
        assertEquals("3.9 km", text(Eta(null, "3.9 km", " ")))
        assertEquals("", text(Eta(null, null, null)))
    }

    @Test
    fun theTimeKeepsTheTrafficsColourUnlessItsTooDark() {
        fun color(asked: Int) = ArrivalPillPainter.parts(Eta("9 min", null, null, timeColor = asked)).single().second
        assertEquals(0xFFFFC107.toInt(), color(0xFFFFC107.toInt()))
        assertEquals(-1, color(0xFF102010.toInt()))
    }
}
