package ca.gureet.rustauto.theme

import ca.gureet.rustauto.compositor.PixelRect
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

    /** A finger landing on a tile or row, and lifting off it: the press shows quickly and fades a little slower. */
    const val PRESS_MS = 90L
    const val RELEASE_MS = 160L

    /** A screen growing out of the launcher tile that opened it. */
    const val ZOOM_MS = 350L

    /**
     * A full-screen app growing out of its place or going back into it, and
     * the rail docking with it. Both ways take [STANDARD], so that one is the
     * other in reverse. The app is solid from [FULL_SCREEN_SOLID_AT] of the way.
     */
    const val FULL_SCREEN_MS = 450L
    const val FULL_SCREEN_SOLID_AT = 0.25f

    /**
     * The launcher's tiles coming in one after another as it opens: each
     * rises [APPEAR_SLIDE_DP] and fades in over [CASCADE_MS], starting
     * [CASCADE_STEP_MS] after the one before, and the last no more than
     * [CASCADE_SPREAD_MS] after the first however many there are.
     */
    const val CASCADE_MS = 260L
    const val CASCADE_STEP_MS = 22L
    const val CASCADE_SPREAD_MS = 180L

    /** The launcher's size as it starts to open, and as it finishes going: smaller when put away, larger when an app opens from it. */
    const val OPEN_SCALE = 0.94f
    const val DISMISS_SCALE = 0.96f
    const val LAUNCH_SCALE = 1.04f

    /** The phone's animations are off (developer options, or accessibility's "Remove animations"). */
    @Volatile
    var reduced: Boolean = false

    /**
     * When tile [index] of [count] starts coming in, in ms after the
     * launcher opened: [CASCADE_STEP_MS] apart, squeezed to fit in
     * [CASCADE_SPREAD_MS].
     */
    fun cascadeDelay(index: Int, count: Int): Long {
        if (index <= 0 || count <= 1) return 0L
        val step = minOf(CASCADE_STEP_MS, CASCADE_SPREAD_MS / (count - 1))
        return index * step
    }

    /**
     * A card growing out of a launcher tile: at [value] 0 the card [to] is
     * shrunk to fit inside [from] and centred on it, at 1 it's in place.
     * Returns the scale about [to]'s centre and how far that centre is moved.
     */
    fun zoom(from: PixelRect, to: PixelRect, value: Float): Zoom {
        val v = value.coerceIn(0f, 1f)
        if (to.width <= 0 || to.height <= 0) return Zoom(1f, 0f, 0f)
        val start = minOf(from.width.toFloat() / to.width, from.height.toFloat() / to.height).coerceIn(0.01f, 1f)
        val away = 1f - v
        return Zoom(
            scale = start + (1f - start) * v,
            dx = away * (from.left + from.width / 2f - (to.left + to.width / 2f)),
            dy = away * (from.top + from.height / 2f - (to.top + to.height / 2f)),
        )
    }
}

/** A card scaled by [scale] about its own centre, which is moved by ([dx], [dy]) pixels. */
data class Zoom(val scale: Float, val dx: Float, val dy: Float)

/**
 * A press on a tile, a row or a button that eases in when the finger lands
 * and out when it lifts or slides off, instead of snapping: [value] is 0
 * (not pressed) to 1 (pressed), for the pressed tint and the
 * [Motion.PRESSED_SCALE] shrink. Holds only the target that was pressed
 * last and the one before it, which is all a single finger needs.
 *
 * Times are `SystemClock.uptimeMillis()`. Pure Kotlin; keep it to the
 * thread that paints.
 */
class PressMotion<T : Any> {
    private var current: T? = null
    private var currentFrom = 0f
    private var currentAt = 0L
    private var released: T? = null
    private var releasedFrom = 0f
    private var releasedAt = 0L

    /** [target] is pressed from [nowMs] (null: nothing is). */
    fun set(target: T?, nowMs: Long) {
        if (target == current) return
        val previous = current
        // Both carry on from where they are, so a quick re-press never jumps.
        val previousValue = previous?.let { value(it, nowMs) } ?: 0f
        val targetValue = target?.let { value(it, nowMs) } ?: 0f
        if (target != null && target == released) released = null
        if (previous != null) {
            released = previous
            releasedFrom = previousValue
            releasedAt = nowMs
        }
        current = target
        currentFrom = targetValue
        currentAt = nowMs
    }

    /** How pressed [target] looks at [nowMs], 0 to 1. */
    fun value(target: T, nowMs: Long): Float = when (target) {
        current -> ease(currentFrom, 1f, nowMs - currentAt, Motion.PRESS_MS)
        released -> ease(releasedFrom, 0f, nowMs - releasedAt, Motion.RELEASE_MS)
        else -> 0f
    }

    /** Something is still easing in or out at [nowMs]. */
    fun running(nowMs: Long): Boolean =
        (current != null && nowMs - currentAt < duration(Motion.PRESS_MS)) ||
            (released != null && nowMs - releasedAt < duration(Motion.RELEASE_MS))

    private fun duration(ms: Long) = if (Motion.reduced) 0L else ms

    private fun ease(from: Float, to: Float, elapsed: Long, ms: Long): Float {
        val total = duration(ms)
        if (total <= 0L || elapsed >= total) return to
        val t = (elapsed.toFloat() / total).coerceIn(0f, 1f)
        return from + (to - from) * Motion.STANDARD.at(t)
    }
}

/**
 * Something that fades and slides in when it's shown and out when it's
 * hidden: [value] goes from 0 (gone) to 1 (in place), eased in with
 * [enterCurve] over [enterMs] and out with [exitCurve] over [exitMs]. Turning around midway starts
 * from where it is, so it never jumps. With [Motion.reduced] both are a
 * [Motion.REDUCED_MS] fade and nothing slides.
 *
 * Times are `SystemClock.uptimeMillis()`. Pure Kotlin; not thread-safe, so
 * keep one to the thread that paints.
 */
class Appearance(
    private val enterMs: Long = Motion.ENTER_MS,
    private val exitMs: Long = Motion.EXIT_MS,
    private val enterCurve: CubicBezier = Motion.EMPHASIZED_DECELERATE,
    private val exitCurve: CubicBezier = Motion.EMPHASIZED_ACCELERATE,
    shown: Boolean = false,
) {
    private var from = if (shown) 1f else 0f
    private var to = from
    private var startMs = 0L
    private var durationMs = 0L

    /** Whether it's (going) in. */
    val shown: Boolean get() = to == 1f

    /** Starts coming in at [nowMs] over [ms], unless it's already in or on its way. */
    fun show(nowMs: Long, ms: Long = enterMs) = go(1f, nowMs, ms)

    /** Starts going out at [nowMs] over [ms], unless it's already out or on its way. */
    fun hide(nowMs: Long, ms: Long = exitMs) = go(0f, nowMs, ms)

    /** Shows or hides. */
    fun set(visible: Boolean, nowMs: Long) = if (visible) show(nowMs) else hide(nowMs)

    private fun go(target: Float, nowMs: Long, ms: Long) {
        if (to == target) return
        from = value(nowMs)
        to = target
        startMs = nowMs
        val full = if (Motion.reduced) Motion.REDUCED_MS else ms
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
            to == 1f -> enterCurve
            else -> exitCurve
        }
        return from + (to - from) * curve.at(t)
    }

    /** Still moving at [nowMs]. */
    fun running(nowMs: Long): Boolean = durationMs > 0L && nowMs < startMs + durationMs

    companion object {
        /** For a full-screen app, and what moves with it. */
        fun fullScreen() = Appearance(Motion.FULL_SCREEN_MS, Motion.FULL_SCREEN_MS, Motion.STANDARD, Motion.STANDARD)
    }

    /** How far to slide it at [nowMs], in dp: [Motion.ENTER_SLIDE_DP] coming in, [Motion.EXIT_SLIDE_DP] going out, 0 when reduced. */
    fun slideDp(nowMs: Long): Float {
        if (Motion.reduced) return 0f
        val away = 1f - value(nowMs)
        return away * if (shown) Motion.ENTER_SLIDE_DP else Motion.EXIT_SLIDE_DP
    }
}
