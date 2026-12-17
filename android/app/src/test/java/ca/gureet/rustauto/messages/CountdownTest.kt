package ca.gureet.rustauto.messages

import org.junit.Assert.assertEquals
import org.junit.Test

class CountdownTest {
    @Test
    fun runsSmoothlyFromWhereItWasHandedOver() {
        val c = Countdown(durationMs = 8_000, elapsedMs = 2_000, sinceMs = 10_000, running = true)
        assertEquals(2_000L, c.elapsedAt(10_000))
        assertEquals(2_016L, c.elapsedAt(10_016))
        assertEquals(0.5f, c.progressAt(12_000), 0.0001f)
        assertEquals(0.25f, c.remainingAt(14_000), 0.0001f)
        // It stops at the end, and a clock behind the hand-over doesn't run it backwards.
        assertEquals(8_000L, c.elapsedAt(99_000))
        assertEquals(2_000L, c.elapsedAt(9_000))
    }

    @Test
    fun pausedStaysPut() {
        val c = Countdown(durationMs = 8_000, elapsedMs = 3_000, sinceMs = 10_000, running = false)
        assertEquals(3_000L, c.elapsedAt(50_000))
        assertEquals(0.625f, c.remainingAt(50_000), 0.0001f)
    }

    @Test
    fun secondsLeftRoundUp() {
        val c = Countdown(durationMs = 3_000, elapsedMs = 0, sinceMs = 0, running = true)
        assertEquals(3, c.secondsLeftAt(0))
        assertEquals(3, c.secondsLeftAt(1))
        assertEquals(2, c.secondsLeftAt(1_000))
        assertEquals(1, c.secondsLeftAt(2_999))
        assertEquals(0, c.secondsLeftAt(3_000))
    }
}
