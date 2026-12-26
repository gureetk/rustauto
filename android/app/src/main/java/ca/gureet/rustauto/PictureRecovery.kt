package ca.gureet.rustauto

/**
 * When to restart a video stream whose encoder failed: at once the first
 * time, then a little later after each failure, and not at all after
 * [DELAYS_NANOS] runs out. A stream that ran for [STEADY_NANOS], or that
 * started for another reason (the driver, or the car giving the screen back),
 * starts the count again.
 *
 * Times are `System.nanoTime()`. For the draw thread only.
 */
class PictureRecovery {
    private var tries = 0
    private var startedNanos = 0L

    /** When to ask for the next restart; null if none is planned. */
    private var retryNanos: Long? = null

    /** The next start is the one asked for here. */
    private var asked = false

    /** A stream starts, and its encoder is about to be created. */
    fun onStarting(nowNanos: Long) {
        if (!asked) tries = 0
        asked = false
        retryNanos = null
        startedNanos = nowNanos
    }

    /** The stream's encoder failed. Returns false if it's time to give up. */
    fun onFailed(nowNanos: Long): Boolean {
        if (nowNanos - startedNanos >= STEADY_NANOS) tries = 0
        val delay = DELAYS_NANOS.getOrNull(tries) ?: return false
        tries++
        retryNanos = nowNanos + delay
        return true
    }

    /**
     * Whether to ask for a restart now; true once per failure. Unless the car
     * is [streaming], the restart is dropped: the car starts the stream
     * itself when it shows rustauto again.
     */
    fun takeRetry(nowNanos: Long, streaming: Boolean): Boolean {
        val at = retryNanos ?: return false
        if (streaming && nowNanos - at < 0L) return false
        retryNanos = null
        asked = streaming
        return streaming
    }

    companion object {
        private const val SECOND = 1_000_000_000L

        /** How long to wait before each restart. */
        val DELAYS_NANOS = listOf(0L, SECOND, 2 * SECOND, 4 * SECOND, 8 * SECOND)

        /** A stream that ran this long had recovered. */
        const val STEADY_NANOS = 10 * SECOND
    }
}
