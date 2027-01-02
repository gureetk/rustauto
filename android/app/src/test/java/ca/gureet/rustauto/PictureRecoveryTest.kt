package ca.gureet.rustauto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureRecoveryTest {
    private var now = 1_000_000_000_000L
    private val recovery = PictureRecovery().apply { onStarting(now) }

    /** Fails the stream, checks that a restart is asked for after [delay] and not before, and starts it. */
    private fun failAndRestart(delay: Long) {
        assertTrue(recovery.onFailed(now))
        if (delay > 0L) {
            now += delay - 1
            assertFalse(recovery.takeRetry(now, streaming = true))
            now += 1
        }
        assertTrue(recovery.takeRetry(now, streaming = true))
        assertFalse("asked for once", recovery.takeRetry(now, streaming = true))
        recovery.onStarting(now)
    }

    @Test
    fun waitsLongerAfterEachFailureAndThenGivesUp() {
        PictureRecovery.DELAYS_NANOS.forEach(::failAndRestart)
        assertFalse(recovery.onFailed(now))
        assertFalse(recovery.takeRetry(now + PictureRecovery.STEADY_NANOS, streaming = true))
    }

    @Test
    fun aSteadyStreamStartsTheCountAgain() {
        PictureRecovery.DELAYS_NANOS.forEach(::failAndRestart)
        now += PictureRecovery.STEADY_NANOS
        failAndRestart(0L)
    }

    @Test
    fun aStartForAnotherReasonStartsTheCountAgain() {
        PictureRecovery.DELAYS_NANOS.forEach(::failAndRestart)
        assertFalse(recovery.onFailed(now))
        // The driver presses Restart picture.
        recovery.onStarting(now)
        failAndRestart(0L)

        // The same while a restart is still planned, which it replaces.
        assertTrue(recovery.onFailed(now))
        recovery.onStarting(now)
        assertFalse(recovery.takeRetry(now + PictureRecovery.STEADY_NANOS, streaming = true))
        failAndRestart(0L)
    }

    @Test
    fun neverRestartsWhileTheCarShowsItsOwnScreen() {
        failAndRestart(0L)
        assertTrue(recovery.onFailed(now))
        assertFalse(recovery.takeRetry(now, streaming = false))
        // Nor late, once the car shows rustauto again: that starts the stream anyway.
        now += PictureRecovery.STEADY_NANOS
        assertFalse(recovery.takeRetry(now, streaming = true))
        recovery.onStarting(now)
        failAndRestart(0L)
    }
}
