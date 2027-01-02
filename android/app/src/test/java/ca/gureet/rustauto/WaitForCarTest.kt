package ca.gureet.rustauto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaitForCarTest {
    private val wait = WaitForCar()

    @Test
    fun waitsAgainAfterADrive() {
        repeat(10) { assertTrue(wait.onEnded(ranMs = 1_800_000L)) }
    }

    @Test
    fun givesUpOnACarThatEndsEverySessionWithinSeconds() {
        assertTrue(wait.onEnded(ranMs = 400L))
        assertTrue(wait.onEnded(ranMs = 0L))
        assertFalse(wait.onEnded(ranMs = WaitForCar.SHORT_MS - 1))
    }

    @Test
    fun onlySessionsInARowCount() {
        repeat(5) {
            assertTrue(wait.onEnded(ranMs = 400L))
            assertTrue(wait.onEnded(ranMs = 400L))
            assertTrue(wait.onEnded(ranMs = WaitForCar.SHORT_MS))
        }
    }

    @Test
    fun startsCountingAgainWhenTheDriverAsks() {
        repeat(WaitForCar.MAX_SHORT) { wait.onEnded(ranMs = 400L) }
        wait.reset()
        assertTrue(wait.onEnded(ranMs = 400L))
    }
}
