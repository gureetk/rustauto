package ca.gureet.rustauto.theme

import kotlin.math.abs

/**
 * A CSS-style cubic Bézier easing curve from (0, 0) to (1, 1) with control
 * points ([x1], [y1]) and ([x2], [y2]), as Material's motion tokens give them.
 */
class CubicBezier(private val x1: Float, private val y1: Float, private val x2: Float, private val y2: Float) {
    /** The eased value at time [t] (0 to 1). */
    fun at(t: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        return sample(y1, y2, solveX(t))
    }

    /** The curve's parameter where its x is [x]: Newton's method, then bisection if that stalls. */
    private fun solveX(x: Float): Float {
        var u = x
        repeat(8) {
            val error = sample(x1, x2, u) - x
            if (abs(error) < EPSILON) return u
            val slope = slope(x1, x2, u)
            if (abs(slope) < 1e-6f) return@repeat
            u -= error / slope
        }
        var low = 0f
        var high = 1f
        u = x
        while (high - low > EPSILON) {
            val value = sample(x1, x2, u)
            if (abs(value - x) < EPSILON) return u
            if (value < x) low = u else high = u
            u = (low + high) / 2f
        }
        return u
    }

    private fun sample(a: Float, b: Float, u: Float): Float {
        val v = 1f - u
        return 3f * v * v * u * a + 3f * v * u * u * b + u * u * u
    }

    private fun slope(a: Float, b: Float, u: Float): Float {
        val v = 1f - u
        return 3f * v * v * a + 6f * v * u * (b - a) + 3f * u * u * (1f - b)
    }

    private companion object {
        const val EPSILON = 1e-4f
    }
}

/**
 * The design's motion: Material 3 easing, transform and opacity only, and a
 * plain 100 ms fade when the phone's animations are turned off. The car video
 * runs at 30 or 60 fps, so these are drawn per video frame, and only while
 * something moves.
 */
object Motion {
    val STANDARD = CubicBezier(0.2f, 0f, 0f, 1f)
    val EMPHASIZED = STANDARD
    val EMPHASIZED_DECELERATE = CubicBezier(0.05f, 0.7f, 0.1f, 1f)
    val EMPHASIZED_ACCELERATE = CubicBezier(0.3f, 0f, 0.8f, 0.15f)

    /** A banner or panel coming in, and going out. */
    const val ENTER_MS = 300L
    const val EXIT_MS = 200L

    /** The widgets fading in when the car screen starts. */
    const val APPEAR_MS = 400L

    /** How far things slide as they come in, and back as they go, in dp. */
    const val ENTER_SLIDE_DP = 24f
    const val EXIT_SLIDE_DP = 16f
    const val APPEAR_SLIDE_DP = 16f

    /** Every transition with animations off: a fade, no slide. */
    const val REDUCED_MS = 100L

    /** How much a pressed button shrinks. */
    const val PRESSED_SCALE = 0.94f

    /** The phone's animations are off (developer options, or accessibility's "Remove animations"). */
    @Volatile
    var reduced: Boolean = false
}

/**
 * Something that fades and slides in when it's shown and out when it's
 * hidden: [value] goes from 0 (gone) to 1 (in place), eased in with
 * [Motion.EMPHASIZED_DECELERATE] over [enterMs] and out with
 * [Motion.EMPHASIZED_ACCELERATE] over [exitMs]. Turning around midway starts
 * from where it is, so it never jumps. With [Motion.reduced] both are a
 * [Motion.REDUCED_MS] fade and nothing slides.
 *
 * Times are `SystemClock.uptimeMillis()`. Pure Kotlin; not thread-safe, so
 * keep one to the thread that paints.
 */
class Appearance(
    private val enterMs: Long = Motion.ENTER_MS,
    private val exitMs: Long = Motion.EXIT_MS,
    shown: Boolean = false,
) {
    private var from = if (shown) 1f else 0f
    private var to = from
    private var startMs = 0L
    private var durationMs = 0L

    /** Whether it's (going) in. */
    val shown: Boolean get() = to == 1f

    /** Starts coming in at [nowMs], unless it's already in or on its way. */
    fun show(nowMs: Long) = go(1f, nowMs)

    /** Starts going out at [nowMs], unless it's already out or on its way. */
    fun hide(nowMs: Long) = go(0f, nowMs)

    /** Shows or hides. */
    fun set(visible: Boolean, nowMs: Long) = if (visible) show(nowMs) else hide(nowMs)

    /** In place at once, with no animation (the first frame after a restart). */
    fun snap(visible: Boolean) {
        from = if (visible) 1f else 0f
        to = from
        durationMs = 0L
    }

    private fun go(target: Float, nowMs: Long) {
        if (to == target) return
        from = value(nowMs)
        to = target
        startMs = nowMs
        val full = if (Motion.reduced) Motion.REDUCED_MS else if (target == 1f) enterMs else exitMs
        // A turn-around midway takes the part of the time that's left to cover.
        durationMs = (full * abs(target - from)).toLong().coerceAtLeast(1L)
    }

    /** 0 (gone) to 1 (in place) at [nowMs], eased. */
    fun value(nowMs: Long): Float {
        if (durationMs <= 0L) return to
        val t = ((nowMs - startMs).toFloat() / durationMs).coerceIn(0f, 1f)
        if (t >= 1f) return to
        val curve = when {
            Motion.reduced -> Motion.STANDARD
            to == 1f -> Motion.EMPHASIZED_DECELERATE
            else -> Motion.EMPHASIZED_ACCELERATE
        }
        return from + (to - from) * curve.at(t)
    }

    /** Still moving at [nowMs]. */
    fun running(nowMs: Long): Boolean = durationMs > 0L && nowMs < startMs + durationMs

    /** How far to slide it at [nowMs], in dp: [Motion.ENTER_SLIDE_DP] coming in, [Motion.EXIT_SLIDE_DP] going out, 0 when reduced. */
    fun slideDp(nowMs: Long): Float {
        if (Motion.reduced) return 0f
        val away = 1f - value(nowMs)
        return away * if (shown) Motion.ENTER_SLIDE_DP else Motion.EXIT_SLIDE_DP
    }
}
