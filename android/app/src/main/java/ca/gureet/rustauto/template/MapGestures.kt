package ca.gureet.rustauto.template

import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * What a gesture on the map asks the car app to do, in surface pixels, as
 * the app's `SurfaceCallback` takes them.
 */
sealed interface MapGesture {
    /** The same gesture with its place on the map, if it has one, [dx] and [dy] pixels further on. */
    fun movedBy(dx: Int, dy: Int): MapGesture = when (this) {
        is Scroll, is Fling -> this
        is Scale -> copy(focusX = focusX + dx, focusY = focusY + dy)
        is Click -> copy(x = x + dx, y = y + dy)
    }

    /**
     * The finger moved: previous minus current position, as Android's
     * `GestureDetector.onScroll()` gives it. A finger moving left gives a
     * positive [distanceX].
     */
    data class Scroll(val distanceX: Float, val distanceY: Float) : MapGesture

    /** The finger left the screen while moving, in pixels per second. */
    data class Fling(val velocityX: Float, val velocityY: Float) : MapGesture

    /**
     * Two fingers spread ([factor] above 1) or pinched (below 1) about
     * ([focusX], [focusY]), since the last scale. A double tap zooms in by
     * [MapGestures.DOUBLE_TAP_FACTOR].
     */
    data class Scale(val focusX: Float, val focusY: Float, val factor: Float) : MapGesture

    /** A single tap on the map. */
    data class Click(val x: Float, val y: Float) : MapGesture
}

/** One finger on the car screen, in visible-area (surface) pixels. */
data class Finger(val id: Int, val x: Float, val y: Float)

/**
 * Turns fingers on the map into the gestures Android Auto sends a navigation
 * app (`onScroll`, `onFling`, `onScale`, `onClick`), with the same
 * thresholds as Android's `GestureDetector` and `ScaleGestureDetector`:
 *
 * - A drag of more than the touch slop scrolls. The first scroll includes the
 *   distance from where the finger went down, so the map stays under it.
 * - Lifting a finger that was still moving flings, with its speed over the
 *   last 100 ms.
 * - Two fingers scroll by their midpoint and, once their distance has changed
 *   by more than the span slop, scale about it.
 * - A tap is a click, sent once no second tap follows within the double-tap
 *   timeout ([confirmTap]); a double tap zooms in by 2 at the first tap.
 *
 * Pure Kotlin, unit tested on the JVM. Main thread only.
 */
class MapGestures {
    /** Pixels per dp, from the dashboard's layout. */
    var density = 1f

    /** A tap is waiting for [confirmTap], in case a second tap makes it a double tap. */
    val tapPending: Boolean get() = pendingTap != null

    /** What the last finished gesture did, for the log, or null for nothing. */
    var lastSummary: String? = null
        private set

    private var fingers: List<Finger> = emptyList()
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var down = false
    private var scrolling = false
    private var multi = false
    private var scaling = false
    private var focusX = 0f
    private var focusY = 0f
    private var startSpan = 0f
    private var lastSpan = 0f
    private val samples = ArrayDeque<Sample>()

    private var pendingTap: Sample? = null
    private var doubleTap: Sample? = null

    private var scrolls = 0
    private var zoom = 1f
    private var fling: MapGesture.Fling? = null

    /**
     * Handles one touch: [action] is the head unit's action (0 press, 1
     * release, 2 drag, 5 and 6 another finger down and up), [actionIndex]
     * the finger it's about, [pointers] every finger down (on a finger up,
     * including the one leaving). Returns the gestures to send, in order.
     */
    fun onTouch(action: Int, actionIndex: Int, pointers: List<Finger>, timeMs: Long): List<MapGesture> {
        if (pointers.isEmpty()) return emptyList()
        return when (action) {
            ACTION_PRESS -> press(pointers, timeMs)
            ACTION_DRAG -> if (down) drag(pointers, timeMs) else emptyList()
            ACTION_POINTER_DOWN -> {
                if (down) pointerDown(pointers)
                emptyList()
            }
            ACTION_POINTER_UP -> {
                if (down) pointerUp(pointers.filterIndexed { i, _ -> i != actionIndex })
                emptyList()
            }
            ACTION_RELEASE -> if (down) release(pointers, timeMs) else emptyList()
            else -> emptyList()
        }
    }

    /**
     * The double-tap timeout has passed since a tap at [nowMs]: returns the
     * click if no second tap came. Returns null if it's too early, so a
     * reminder set for an earlier tap doesn't confirm a later one.
     */
    fun confirmTap(nowMs: Long): MapGesture.Click? {
        val tap = pendingTap ?: return null
        if (nowMs - tap.time < DOUBLE_TAP_TIMEOUT_MS) return null
        pendingTap = null
        return MapGesture.Click(tap.x, tap.y)
    }

    /** Forgets the fingers and any waiting tap, for example when the map goes away. */
    fun cancel() {
        down = false
        fingers = emptyList()
        samples.clear()
        pendingTap = null
        doubleTap = null
    }

    private fun press(pointers: List<Finger>, timeMs: Long): List<MapGesture> {
        val out = mutableListOf<MapGesture>()
        val first = pointers.first()
        val waiting = pendingTap
        pendingTap = null
        doubleTap = null
        if (waiting != null) {
            val near = hypot(first.x - waiting.x, first.y - waiting.y) <= px(DOUBLE_TAP_SLOP_DP)
            if (near && timeMs - waiting.time <= DOUBLE_TAP_TIMEOUT_MS) {
                doubleTap = waiting
            } else {
                // A new touch elsewhere: the earlier tap was a single one.
                out += MapGesture.Click(waiting.x, waiting.y)
            }
        }
        fingers = pointers
        down = true
        downX = first.x
        downY = first.y
        downTime = timeMs
        scrolling = false
        multi = pointers.size > 1
        scaling = false
        setFocus()
        startSpan = span()
        lastSpan = startSpan
        samples.clear()
        samples.addLast(Sample(focusX, focusY, timeMs))
        scrolls = 0
        zoom = 1f
        fling = null
        lastSummary = null
        return out
    }

    private fun drag(pointers: List<Finger>, timeMs: Long): List<MapGesture> {
        val out = mutableListOf<MapGesture>()
        fingers = pointers
        val previousX = focusX
        val previousY = focusY
        val (x, y) = focus()
        if (!scrolling) {
            val moved = if (multi) hypot(x - previousX, y - previousY) else hypot(x - downX, y - downY)
            if (moved > px(TOUCH_SLOP_DP)) {
                scrolling = true
                doubleTap = null
            }
        }
        if (scrolling && (x != previousX || y != previousY)) {
            out += MapGesture.Scroll(previousX - x, previousY - y)
            scrolls++
            focusX = x
            focusY = y
        }
        if (fingers.size >= 2) {
            val span = span()
            if (!scaling && abs(span - startSpan) > px(SPAN_SLOP_DP)) {
                // As ScaleGestureDetector: the scale starts from here, without the slop.
                scaling = true
                lastSpan = span
            } else if (scaling && lastSpan > 0f && span > 0f && span != lastSpan) {
                val factor = span / lastSpan
                out += MapGesture.Scale(x, y, factor)
                zoom *= factor
                lastSpan = span
            }
        }
        addSample(x, y, timeMs)
        return out
    }

    private fun pointerDown(pointers: List<Finger>) {
        fingers = pointers
        multi = true
        doubleTap = null
        // Start again from the new midpoint and spread, so nothing jumps.
        setFocus()
        startSpan = span()
        lastSpan = startSpan
        scaling = false
        samples.clear()
    }

    private fun pointerUp(remaining: List<Finger>) {
        if (remaining.isEmpty()) return
        fingers = remaining
        setFocus()
        startSpan = span()
        lastSpan = startSpan
        scaling = false
        samples.clear()
    }

    private fun release(pointers: List<Finger>, timeMs: Long): List<MapGesture> {
        val out = mutableListOf<MapGesture>()
        val last = pointers.first()
        down = false
        if (scrolling) {
            if (!multi && (last.x != focusX || last.y != focusY)) {
                out += MapGesture.Scroll(focusX - last.x, focusY - last.y)
                scrolls++
            }
            addSample(last.x, last.y, timeMs)
            if (!multi) velocity(timeMs)?.let { out += it; fling = it }
        } else if (!multi && timeMs - downTime < LONG_PRESS_MS) {
            val first = doubleTap
            if (first != null) {
                out += MapGesture.Scale(first.x, first.y, DOUBLE_TAP_FACTOR)
                zoom *= DOUBLE_TAP_FACTOR
            } else {
                pendingTap = Sample(downX, downY, timeMs)
            }
        }
        doubleTap = null
        fingers = emptyList()
        samples.clear()
        lastSummary = summary()
        return out
    }

    private fun summary(): String? {
        val parts = mutableListOf<String>()
        if (scrolls > 0) parts += "drag ($scrolls moves)"
        if (zoom != 1f) parts += "zoom x${String.format(Locale.ROOT, "%.2f", zoom)}"
        fling?.let { parts += "fling ${it.velocityX.toInt()},${it.velocityY.toInt()} px/s" }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    /** The finger's speed over the last [VELOCITY_WINDOW_MS], or null if too slow to fling. */
    private fun velocity(nowMs: Long): MapGesture.Fling? {
        val window = samples.filter { nowMs - it.time <= VELOCITY_WINDOW_MS }
        if (window.size < 2) return null
        val oldest = window.first()
        val newest = window.last()
        val seconds = (newest.time - oldest.time) / 1000f
        if (seconds <= 0f) return null
        var vx = (newest.x - oldest.x) / seconds
        var vy = (newest.y - oldest.y) / seconds
        val speed = hypot(vx, vy)
        if (speed < px(MIN_FLING_DP_S)) return null
        val max = px(MAX_FLING_DP_S)
        if (speed > max) {
            val k = max / speed
            vx *= k
            vy *= k
        }
        return MapGesture.Fling(vx, vy)
    }

    private fun addSample(x: Float, y: Float, timeMs: Long) {
        samples.addLast(Sample(x, y, timeMs))
        while (samples.size > 2 && timeMs - samples.first().time > VELOCITY_WINDOW_MS) samples.removeFirst()
    }

    private fun setFocus() {
        val (x, y) = focus()
        focusX = x
        focusY = y
    }

    private fun focus(): Pair<Float, Float> {
        val n = fingers.size.coerceAtLeast(1)
        return fingers.sumOf { it.x.toDouble() }.toFloat() / n to fingers.sumOf { it.y.toDouble() }.toFloat() / n
    }

    /** Twice the fingers' average distance from their midpoint, as ScaleGestureDetector measures it. */
    private fun span(): Float {
        if (fingers.size < 2) return 0f
        val (x, y) = focus()
        val n = fingers.size
        val dx = fingers.sumOf { abs(it.x - x).toDouble() }.toFloat() / n
        val dy = fingers.sumOf { abs(it.y - y).toDouble() }.toFloat() / n
        return hypot(dx * 2, dy * 2)
    }

    private fun px(dp: Float): Float = dp * min(density, MAX_DENSITY).coerceAtLeast(MIN_DENSITY)

    private data class Sample(val x: Float, val y: Float, val time: Long)

    companion object {
        const val ACTION_PRESS = 0
        const val ACTION_RELEASE = 1
        const val ACTION_DRAG = 2
        const val ACTION_POINTER_DOWN = 5
        const val ACTION_POINTER_UP = 6

        // Android's ViewConfiguration defaults.
        const val TOUCH_SLOP_DP = 8f
        const val SPAN_SLOP_DP = 16f
        const val DOUBLE_TAP_SLOP_DP = 100f
        const val DOUBLE_TAP_TIMEOUT_MS = 300L
        const val LONG_PRESS_MS = 500L
        const val MIN_FLING_DP_S = 50f
        const val MAX_FLING_DP_S = 8000f
        const val VELOCITY_WINDOW_MS = 100L

        /** How much a double tap zooms in. */
        const val DOUBLE_TAP_FACTOR = 2f

        private const val MIN_DENSITY = 0.5f
        private const val MAX_DENSITY = 8f
    }
}
