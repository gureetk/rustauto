package ca.gureet.rustauto.template

import kotlin.math.roundToInt

/** Which way an arrow of the pan pad moves the view: [dx] to the right, [dy] down. */
enum class PanDirection(val dx: Int, val dy: Int) {
    UP(0, -1),
    LEFT(-1, 0),
    RIGHT(1, 0),
    DOWN(0, 1),
}

/**
 * Moves the map while a finger holds one of the pan pad's arrows, as a
 * steady drag would: the app gets the same `onScroll` it gets for a finger
 * on the map ([MapGesture.Scroll]). A tap moves it for [TAP_MS], so a short
 * touch on a bumpy road still does something.
 *
 * Pure Kotlin, unit tested on the JVM. Main thread only.
 */
class MapMover {
    /** Pixels per dp, from the dashboard's layout. */
    var density = 1f

    private var direction: PanDirection? = null
    private var held = false
    private var startMs = 0L
    private var lastMs = 0L

    /** The map is moving, or about to. */
    val moving: Boolean get() = direction != null

    /** A finger went down on the arrow for [to] at [nowMs]. */
    fun press(to: PanDirection, nowMs: Long) {
        direction = to
        held = true
        startMs = nowMs
        lastMs = nowMs
    }

    /** The finger came up or slid off: the map stops, once it has moved a tap's worth. */
    fun release() {
        held = false
    }

    /** Stops at once: the map went away, or a second finger landed. */
    fun cancel() {
        direction = null
        held = false
    }

    /** How far to move the map now, [nowMs], since the last step; null when it hasn't moved. Call it once a frame while [moving]. */
    fun step(nowMs: Long): MapGesture.Scroll? {
        val to = direction ?: return null
        val until = if (held) nowMs else minOf(nowMs, startMs + TAP_MS)
        val elapsed = (until - lastMs).coerceIn(0, MAX_STEP_MS)
        lastMs = nowMs
        if (!held && nowMs >= startMs + TAP_MS) direction = null
        val distance = (elapsed * SPEED_DP_S * density / 1000f).roundToInt()
        if (distance == 0) return null
        return MapGesture.Scroll(to.dx * distance.toFloat(), to.dy * distance.toFloat())
    }

    companion object {
        /** About a second and a half across an 800x480 dp screen's height. */
        const val SPEED_DP_S = 320f
        const val TAP_MS = 350L

        /** A late frame doesn't make the map jump. */
        const val MAX_STEP_MS = 100L
    }
}
