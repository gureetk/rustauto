package ca.gureet.rustauto

/**
 * When the draw thread next looks at the car screen's layers, and whether it
 * sends what it finds.
 *
 * Frames are due at a steady rate. With [VideoTuning.skipUnchanged], one that
 * would look like the frame before is left out, so the head unit only has to
 * decode what's new. Two exceptions keep the newest picture from getting
 * stuck on the way:
 *
 * - Once nothing has changed for [SETTLE_NANOS], the same picture goes out
 *   [REPEATS] more times: the phone's encoder and the head unit's decoder may
 *   each hold a few frames back until more arrive.
 * - After that, one frame still goes out every [IDLE_NANOS].
 *
 * Times are `System.nanoTime()`. Pure Kotlin, unit tested on the JVM; for the
 * draw thread only.
 */
class FrameSchedule {
    /** When the next frame is due; null for at once. */
    private var dueNanos: Long? = null

    /** When the last frame was sent; null if this stream has had none. */
    private var sentNanos: Long? = null

    /** When the last one with something new in it was sent, and how many more times to send that picture. */
    private var changeSentNanos = 0L
    private var repeatsLeft = 0

    /** The stream starts over (or stops): the next frame is due at once, and is sent whatever it shows. */
    fun reset() {
        dueNanos = null
        sentNanos = null
        repeatsLeft = 0
    }

    /** How long until the next frame is due, at [nowNanos]; 0 if it is. */
    fun waitNanos(nowNanos: Long): Long = dueNanos?.let { (it - nowNanos).coerceAtLeast(0L) } ?: 0L

    /** Whether to send the frame due now. [changed]: it would look different from the last one sent. */
    fun shouldSend(nowNanos: Long, changed: Boolean, skipUnchanged: Boolean): Boolean {
        val sent = sentNanos ?: return true
        if (changed || !skipUnchanged) return true
        val repeat = repeatsLeft > 0 && nowNanos - changeSentNanos >= SETTLE_NANOS
        return repeat || nowNanos - sent >= IDLE_NANOS
    }

    /** The frame due now was sent, at [fps] frames a second. */
    fun onSent(nowNanos: Long, changed: Boolean, fps: Int) {
        if (changed || sentNanos == null) {
            changeSentNanos = nowNanos
            repeatsLeft = REPEATS
        } else if (repeatsLeft > 0) {
            repeatsLeft--
        }
        sentNanos = nowNanos
        advance(nowNanos, fps)
    }

    /** The frame due now was left out. */
    fun onSkipped(nowNanos: Long, fps: Int) = advance(nowNanos, fps)

    /** Keeps the beat for a frame up to one interval late; later than that, the beat starts again from now. */
    private fun advance(nowNanos: Long, fps: Int) {
        val interval = NANOS_PER_SECOND / fps.coerceAtLeast(1)
        val due = dueNanos
        dueNanos = if (due != null && nowNanos - due <= interval) due + interval else nowNanos + interval
    }

    companion object {
        private const val NANOS_PER_SECOND = 1_000_000_000L

        /** How long nothing has to change before the last picture is sent again. */
        const val SETTLE_NANOS = 100_000_000L

        /** How many more times it's sent, at the full rate. */
        const val REPEATS = 6

        /** The longest gap between frames while nothing changes. */
        const val IDLE_NANOS = 500_000_000L
    }
}
