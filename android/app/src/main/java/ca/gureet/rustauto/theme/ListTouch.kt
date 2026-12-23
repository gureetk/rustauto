package ca.gureet.rustauto.theme

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.roundToInt

/** Runs a fling's steps: once a frame, on the main thread. Tests stand in their own. */
interface Frames {
    /** The time now, on the clock the touches use (`SystemClock.uptimeMillis()`). */
    fun now(): Long

    /** Runs [step] once, a frame from now. */
    fun next(step: Runnable)

    /** [step] won't run after all. */
    fun cancel(step: Runnable)

    /** The phone's own, on the main thread. */
    class OnMain : Frames {
        private val main = Handler(Looper.getMainLooper())

        override fun now(): Long = SystemClock.uptimeMillis()

        override fun next(step: Runnable) {
            main.postDelayed(step, DragScroll.FRAME_MS)
        }

        override fun cancel(step: Runnable) = main.removeCallbacks(step)
    }
}

/**
 * One finger on a screen with buttons and a list, as on a phone: a tap is a
 * press and a release on the same target; a press that slides off does
 * nothing; a drag over a list that's longer than the screen scrolls it, and
 * lifting a moving finger leaves it gliding ([DragScroll]).
 *
 * [T] is what the screen's layout can be hit on. The owner lays out again
 * with [offset] when [drag] says so and on each [onScroll]. [maxScroll] is
 * how far the list can scroll now, or null while the screen is closed, which
 * stops a glide. Main thread only.
 */
class ListTouch<T : Any>(
    private val frames: Frames,
    private val maxScroll: () -> Int?,
    private val onScroll: () -> Unit,
) {
    private val scroller = DragScroll()
    private var scrolls = false

    /** What's under the finger while it's down, drawn as pressed. */
    var pressed: T? = null
        private set

    /** Pixels scrolled. */
    val offset: Int get() = scroller.offset

    /** Moves a glide on by a frame, until it stops. */
    private val step = object : Runnable {
        override fun run() {
            val max = maxScroll() ?: return cancel()
            if (!scroller.flinging) return
            val moving = scroller.step(frames.now(), max)
            onScroll()
            // Laying out may have ended it.
            if (moving && scroller.flinging) frames.next(this)
        }
    }

    /**
     * A finger went down on [target], if anything, at height [y]. It stops a
     * glide. With [scrolls] it may scroll the list, and stopping a glide is
     * all it does; elsewhere on the screen it's still a tap.
     */
    fun press(y: Int, timeMs: Long, target: T?, scrolls: Boolean) {
        frames.cancel(step)
        this.scrolls = scrolls
        val caught = scroller.press(y, timeMs)
        pressed = target.takeUnless { scrolls && caught }
    }

    /**
     * The finger moved to height [y]; [target] is what's under it now, and
     * [unit] is pixels per dp. Returns true when it scrolled the list.
     */
    fun drag(y: Int, timeMs: Long, unit: Float, target: T?): Boolean {
        if (scrolls && scroller.drag(y, timeMs, maxScroll() ?: 0, (DragScroll.SLOP_DP * unit).roundToInt())) {
            pressed = null
            return true
        }
        if (target != pressed) pressed = null
        return false
    }

    /** The finger came up on [target]. Returns what was tapped, if anything. */
    fun release(timeMs: Long, unit: Float, target: T?): T? {
        val tapped = pressed?.takeIf { it == target }
        pressed = null
        if (scrolls) {
            scroller.release(timeMs, maxScroll() ?: 0, unit)
            if (scroller.flinging) frames.next(step)
        }
        scrolls = false
        return tapped
    }

    /** Forgets the finger and stops a glide: a second finger landed, or the screen closed or moved under it. */
    fun cancel() {
        frames.cancel(step)
        scroller.cancel()
        pressed = null
        scrolls = false
    }

    /** Lets go of what's pressed, because the targets moved; the finger can still scroll. */
    fun releasePressed() {
        pressed = null
    }

    /** Jumps to [to] pixels (another list), stopping a glide. */
    fun reset(to: Int = 0) {
        frames.cancel(step)
        scroller.reset(to)
    }

    /** Keeps the scroll inside 0 to [max], where the list was just laid out. */
    fun clamp(max: Int) = scroller.clamp(max)
}
