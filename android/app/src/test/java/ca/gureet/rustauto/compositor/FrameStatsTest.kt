package ca.gureet.rustauto.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FrameStatsTest {
    private val ms = 1_000_000L

    @Test
    fun newFramesAndTheirAgeAreCountedEachInterval() {
        val stats = FrameStats("map app")
        val start = 1_000_000 * ms
        // 30 new frames a second for 10 s, each drawn 20 ms after it was posted,
        // and every frame drawn twice (the second draw isn't a new frame).
        var line: String? = null
        for (i in 0 until 300) {
            val posted = start + i * 33 * ms
            assertNull(stats.onDrawn(posted + 20 * ms, posted))
            line = stats.onDrawn(posted + 25 * ms, posted) ?: line
        }
        assertNull(line)
        line = stats.onDrawn(start + 10_020 * ms, start + 299 * 33 * ms)
        assertEquals("map app: 300 new frames in 10.0 s (30.0 fps), 20 ms old when drawn on average, oldest 20 ms", line)
    }

    @Test
    fun aFrozenProducerSaysWhenItsLastFrameCame() {
        val stats = FrameStats("map app")
        val start = 5_000 * ms
        assertNull(stats.onDrawn(start, 0L))
        assertEquals("map app: no new frames in 10.0 s; none yet", stats.onDrawn(start + 10_000 * ms, 0L))
        assertNull(stats.onDrawn(start + 11_000 * ms, start + 11_000 * ms))
        assertEquals(
            "map app: 1 new frame in 10.0 s (0.1 fps), 0 ms old when drawn on average, oldest 0 ms",
            stats.onDrawn(start + 20_000 * ms, start + 11_000 * ms),
        )
        assertEquals(
            "map app: no new frames in 10.0 s; the last one came 19.0 s ago",
            stats.onDrawn(start + 30_000 * ms, start + 11_000 * ms),
        )
    }

    @Test
    fun timestampsOnAnotherClockAreNotCountedAsAges() {
        val stats = FrameStats("map app")
        assertNull(stats.onDrawn(1_000 * ms, 900_000_000 * ms))
        assertEquals("map app: 1 new frame in 10.0 s (0.1 fps)", stats.onDrawn(11_000 * ms, 900_000_000 * ms))
    }
}
