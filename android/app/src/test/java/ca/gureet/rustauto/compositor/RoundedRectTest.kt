package ca.gureet.rustauto.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RoundedRectTest {
    private fun points(r: RoundedRect) = r.fan(200, 100).toList().chunked(2) { (x, y) -> x * 200 to y * 100 }

    @Test
    fun theOutlineClosesAndTouchesEveryEdge() {
        val outline = points(RoundedRect(PixelRect(20, 10, 160, 80), corner = 15))
        assertEquals(RoundedRect.FAN_POINTS, outline.size)
        assertEquals(100f to 50f, outline.first())
        val edge = outline.drop(1)
        assertEquals(edge.first(), edge.last())
        assertEquals(20f, edge.minOf { it.first }, 0.01f)
        assertEquals(180f, edge.maxOf { it.first }, 0.01f)
        assertEquals(10f, edge.minOf { it.second }, 0.01f)
        assertEquals(90f, edge.maxOf { it.second }, 0.01f)
        // Nothing in the corners themselves.
        assertTrue(edge.none { it.first < 23f && it.second < 13f })
    }

    @Test
    fun noCornerIsAPlainRectangle() {
        val outline = points(RoundedRect(PixelRect(0, 0, 200, 100), corner = 0)).drop(1).toSet()
        assertEquals(setOf(0f to 0f, 200f to 0f, 200f to 100f, 0f to 100f), outline)
    }
}
