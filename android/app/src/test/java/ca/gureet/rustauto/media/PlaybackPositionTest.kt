package ca.gureet.rustauto.media

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackPositionTest {
    @Test
    fun playingTracksMoveWithTheClockAndStopAtTheEnd() {
        val p = PlaybackPosition(positionMs = 60_000, updatedAtMs = 1_000, speed = 1f, playing = true, durationMs = 90_000)
        assertEquals(60_000, p.at(1_000))
        assertEquals(62_500, p.at(3_500))
        assertEquals(90_000, p.at(1_000_000))
        assertEquals(1f, p.fraction(1_000_000), 0f)
    }

    @Test
    fun pausedTracksStayPut() {
        val p = PlaybackPosition(42_000, 1_000, 1f, playing = false, durationMs = 90_000)
        assertEquals(42_000, p.at(50_000))
    }

    @Test
    fun speedAndMissingDurationAreHandled() {
        val p = PlaybackPosition(0, 0, 2f, playing = true, durationMs = 0)
        assertEquals(20_000, p.at(10_000))
        assertEquals(0f, p.fraction(10_000), 0f)
        // A clock that went backwards doesn't move the track back.
        assertEquals(0, p.at(-5_000))
    }

    @Test
    fun formatsTimes() {
        assertEquals("0:00", PlaybackPosition.format(0))
        assertEquals("1:42", PlaybackPosition.format(102_400))
        assertEquals("1:02:03", PlaybackPosition.format(3_723_000))
        assertEquals("0:00", PlaybackPosition.format(-5))
    }
}
