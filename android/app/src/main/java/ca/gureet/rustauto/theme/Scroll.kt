package ca.gureet.rustauto.theme

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * One finger scrolling a list or a grid up and down, as a phone's lists do:
 *
 * - A drag of more than the touch slop scrolls it, and from then on the
 *   finger is a scroll, not a tap.
 * - Lifting a finger that was still moving flings the content: it carries
 *   on at the finger's speed (over its last [VELOCITY_WINDOW_MS]) and slows
 *   down exponentially, with a [TIME_CONSTANT_MS] time constant, until it
 *   stops or reaches an end. The owner calls [step] once a frame meanwhile.
 * - A finger landing on content that's still moving stops it, and that
 *   touch is a catch, not a tap.
 *
 * [offset] is how far the content is scrolled, from 0 to the caller's
 * `max`, in pixels. Times are `SystemClock.uptimeMillis()`. Pure Kotlin,
 * unit tested on the JVM. Main thread only.
 */
class DragScroll {
    private var position = 0f
    private var startY = 0
    private var lastY = 0
    private var caught = false
    private val sampleY = IntArray(SAMPLES)
    private val sampleTime = LongArray(SAMPLES)
    private var samples = 0

    private var flingFrom = 0f
    private var flingVelocity = 0f
    private var flingStart = 0L
    private var stopVelocity = 0f

    /** Pixels scrolled. */
    val offset: Int get() = position.roundToInt()

    /** The finger that's down is scrolling, so it's no longer a tap. */
    var dragging = false
        private set

    /** The content is still moving after a fling. */
    val flinging: Boolean get() = flingVelocity != 0f

    /** Jumps to [to] pixels (a new list, the layout's clamp), stopping any fling. */
    fun reset(to: Int = 0) {
        position = to.coerceAtLeast(0).toFloat()
        flingVelocity = 0f
    }

    /** Keeps the position inside 0 to [max] when the content shrinks. */
    fun clamp(max: Int) {
        val limit = max.coerceAtLeast(0).toFloat()
        if (position > limit) position = limit
        if (position < 0f) position = 0f
    }

    /** A finger went down at [y]. Returns true when it caught a fling, so it isn't a tap. */
    fun press(y: Int, timeMs: Long): Boolean {
        caught = flinging
        flingVelocity = 0f
        dragging = false
        startY = y
        lastY = y
        samples = 0
        addSample(y, timeMs)
        return caught
    }

    /**
     * The finger moved to [y]. Scrolls once it has gone [slop] pixels, if
     * there's anything to scroll ([max] above 0). Returns true while it's
     * scrolling.
     */
    fun drag(y: Int, timeMs: Long, max: Int, slop: Int): Boolean {
        addSample(y, timeMs)
        if (!dragging) {
            if (max <= 0 || abs(y - startY) <= slop) return false
            dragging = true
            // Follow the finger from where it crossed the slop, so the content doesn't jump.
            lastY = startY + (sign((y - startY).toFloat()) * slop).roundToInt()
        }
        position = (position + (lastY - y)).coerceIn(0f, max.coerceAtLeast(0).toFloat())
        lastY = y
        return true
    }

    /**
     * The finger lifted at [timeMs]. A finger that was scrolling fast enough
     * starts a fling, unless the content is already at the end it's heading
     * for. [unit] is pixels per dp. Returns true when the touch was a scroll
     * or a catch, so it isn't a tap.
     */
    fun release(timeMs: Long, max: Int, unit: Float): Boolean {
        val wasScroll = dragging || caught
        if (dragging) {
            val v = velocity(timeMs)
            val fast = abs(v) >= MIN_FLING_DP_MS * unit
            val room = if (v > 0f) position < max else position > 0f
            if (fast && room) {
                val limit = MAX_FLING_DP_MS * unit
                flingVelocity = v.coerceIn(-limit, limit)
                flingFrom = position
                flingStart = timeMs
                stopVelocity = STOP_DP_MS * unit
            }
        }
        dragging = false
        caught = false
        samples = 0
        return wasScroll
    }

    /** Forgets the finger (a second one landed, or the screen closed); a fling stops too. */
    fun cancel() {
        dragging = false
        caught = false
        samples = 0
        flingVelocity = 0f
    }

    /** Moves a fling on to [nowMs]. Returns true while it's still moving; it stops at either end. */
    fun step(nowMs: Long, max: Int): Boolean {
        if (!flinging) return false
        val t = (nowMs - flingStart).coerceAtLeast(0L).toFloat()
        val decay = exp(-t / TIME_CONSTANT_MS)
        val target = flingFrom + flingVelocity * TIME_CONSTANT_MS * (1f - decay)
        val limit = max.coerceAtLeast(0).toFloat()
        position = target.coerceIn(0f, limit)
        if (position != target || abs(flingVelocity * decay) < stopVelocity) flingVelocity = 0f
        return flinging
    }

    /** The finger's speed over its last [VELOCITY_WINDOW_MS] before [nowMs], in pixels per ms; positive scrolls down the list. */
    private fun velocity(nowMs: Long): Float {
        if (samples < 2) return 0f
        val newest = (samples - 1) % SAMPLES
        if (nowMs - sampleTime[newest] > VELOCITY_WINDOW_MS) return 0f
        var oldest = newest
        val count = minOf(samples, SAMPLES)
        for (i in 1 until count) {
            val index = (newest - i + SAMPLES) % SAMPLES
            if (nowMs - sampleTime[index] > VELOCITY_WINDOW_MS) break
            oldest = index
        }
        val ms = sampleTime[newest] - sampleTime[oldest]
        if (ms <= 0L) return 0f
        return (sampleY[oldest] - sampleY[newest]).toFloat() / ms
    }

    private fun addSample(y: Int, timeMs: Long) {
        val index = samples % SAMPLES
        sampleY[index] = y
        sampleTime[index] = timeMs
        samples++
    }

    companion object {
        /** How quickly a fling slows down: its speed falls to 37% after this long. */
        const val TIME_CONSTANT_MS = 325f
        const val VELOCITY_WINDOW_MS = 100L

        /** Android's slowest and fastest flings (50 and 8000 dp/s), and where one stops (20 dp/s). */
        const val MIN_FLING_DP_MS = 0.05f
        const val MAX_FLING_DP_MS = 8f
        const val STOP_DP_MS = 0.02f

        /** Android's touch slop: a finger moving less than this is still a tap. */
        const val SLOP_DP = 8f

        /** A frame's worth of time between [step]s while a fling runs. */
        const val FRAME_MS = 16L

        private const val SAMPLES = 16
    }
}
