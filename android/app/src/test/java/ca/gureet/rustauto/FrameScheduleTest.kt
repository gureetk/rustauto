package ca.gureet.rustauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameScheduleTest {
    private val schedule = FrameSchedule()

    /** Not zero: `System.nanoTime()` starts anywhere, below zero too. */
    private var now = -5_000 * MS

    /**
     * Plays the draw loop for [millis], waiting exactly as long as the
     * schedule says before each frame, and returns when frames were sent.
     * [changedAt] says whether the picture changed since the last frame sent.
     */
    private fun run(
        millis: Long,
        fps: Int = 24,
        skipUnchanged: Boolean = true,
        changedAt: (Long) -> Boolean = { false },
    ): List<Long> {
        val end = now + millis * MS
        val sent = mutableListOf<Long>()
        while (true) {
            val due = now + schedule.waitNanos(now)
            if (due >= end) break
            now = due
            val changed = changedAt(now)
            if (schedule.shouldSend(now, changed, skipUnchanged)) {
                sent += now
                schedule.onSent(now, changed, fps)
            } else {
                schedule.onSkipped(now, fps)
            }
        }
        now = end
        return sent
    }

    @Test
    fun aMovingPictureGoesOutAtTheFrameRate() {
        for (fps in listOf(24, 30, 60)) {
            schedule.reset()
            val sent = run(millis = 10_000, fps = fps) { true }
            assertEquals("at $fps fps", fps * 10.0, sent.size.toDouble(), 1.0)
            sent.zipWithNext().forEach { (a, b) -> assertEquals(1_000_000_000L / fps, b - a) }
        }
    }

    @Test
    fun aStillPictureGoesOutTwiceASecond() {
        run(millis = 1_000)
        val sent = run(millis = 10_000)
        assertTrue("sent ${sent.size}", sent.size in 18..21)
        // Never much longer than half a second without a frame.
        sent.zipWithNext().forEach { (a, b) -> assertTrue("gap ${(b - a) / MS} ms", b - a <= 545 * MS) }
    }

    @Test
    fun aPictureThatChangesLessOftenIsOnlySentWhenItChanges() {
        // A map drawn 12 times a second: every other frame is new.
        var frame = 0
        val sent = run(millis = 10_000) { frame++ % 2 == 0 }
        assertEquals(120.0, sent.size.toDouble(), 1.0)
        sent.zipWithNext().forEach { (a, b) -> assertEquals(2 * FRAME_24, b - a) }
    }

    @Test
    fun aSingleChangeIsSentAtOnceAndRepeatedOnceItSettles() {
        run(millis = 2_000)
        // The picture changes once, between two frames.
        val changeAt = now + 10 * MS
        var shown = false
        val sent = run(millis = 480) { at ->
            val changed = !shown && at >= changeAt
            if (changed) shown = true
            changed
        }.filter { it >= changeAt }
        // Within a frame's time.
        assertTrue("after ${(sent.first() - changeAt) / MS} ms", sent.first() - changeAt <= FRAME_24)
        // Then, once it has settled, at the full rate, so it can't get stuck in an encoder or a decoder.
        val repeats = sent.drop(1)
        assertEquals(FrameSchedule.REPEATS, repeats.size)
        val settled = repeats.first() - sent.first()
        assertTrue("settled ${settled / MS} ms", settled in FrameSchedule.SETTLE_NANOS..FrameSchedule.SETTLE_NANOS + FRAME_24)
        repeats.zipWithNext().forEach { (a, b) -> assertEquals(FRAME_24, b - a) }
    }

    @Test
    fun aNewStreamStartsAtOnceWhateverThePictureShows() {
        run(millis = 3_000)
        schedule.reset()
        assertEquals(0L, schedule.waitNanos(now))
        assertTrue(schedule.shouldSend(now, changed = false, skipUnchanged = true))
        // The first picture is repeated like any new one.
        assertEquals(1 + FrameSchedule.REPEATS, run(millis = 480).size)
    }

    @Test
    fun withSkippingOffEveryFrameGoesOut() {
        assertEquals(240.0, run(millis = 10_000, skipUnchanged = false).size.toDouble(), 1.0)
    }

    @Test
    fun switchingSkippingAndTheRateAppliesToTheNextFrame() {
        run(millis = 2_000)
        assertFalse(schedule.shouldSend(now, changed = false, skipUnchanged = true))
        assertTrue(schedule.shouldSend(now, changed = false, skipUnchanged = false))
        assertEquals(30.0, run(millis = 1_000, fps = 30, skipUnchanged = false).size.toDouble(), 1.0)
        assertEquals(24.0, run(millis = 1_000, fps = 24, skipUnchanged = false).size.toDouble(), 1.0)
    }

    @Test
    fun aSlowFrameDoesNotShiftTheBeatButALongStallRestartsIt() {
        schedule.onSent(now, changed = true, fps = 24)
        val start = now
        // 10 ms late: the frame after it is still on the beat.
        now = start + FRAME_24 + 10 * MS
        assertEquals(0L, schedule.waitNanos(now))
        schedule.onSent(now, changed = true, fps = 24)
        assertEquals(FRAME_24 - 10 * MS, schedule.waitNanos(now))
        // A second late: no burst of frames to catch up.
        now = start + 1_000 * MS
        schedule.onSent(now, changed = true, fps = 24)
        assertEquals(FRAME_24, schedule.waitNanos(now))
    }

    private companion object {
        const val MS = 1_000_000L
        const val FRAME_24 = 1_000_000_000L / 24
    }
}
