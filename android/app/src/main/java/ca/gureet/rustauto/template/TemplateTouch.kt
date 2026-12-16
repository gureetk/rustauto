package ca.gureet.rustauto.template

import kotlin.math.abs

/**
 * Turns one finger on a car app's screen into taps and list scrolling, as a
 * phone would: a tap is a press and a release on the same button, row or
 * key; a press that slides off does nothing; a drag of more than the touch
 * slop over a list that's longer than the screen scrolls it instead.
 *
 * Coordinates are visible-area pixels. Pure Kotlin, unit tested on the JVM.
 * Main thread only.
 */
class TemplateTouch {
    /** What's under the finger while it's down, drawn as pressed. */
    var pressed: TemplateTarget? = null
        private set

    /** The finger is scrolling the list. */
    var scrolling = false
        private set

    private var canScroll = false
    private var startY = 0
    private var lastY = 0

    /**
     * A finger went down at ([x], [y]). Returns false when the point is
     * outside the screen's cards and buttons, so the touch is for the map.
     */
    fun press(x: Int, y: Int, layout: TemplateLayout): Boolean {
        val target = layout.hitTest(x, y) ?: return false
        pressed = target.takeIf { it != TemplateTarget.Surface }
        canScroll = layout.scrollsAt(x, y)
        scrolling = false
        startY = y
        lastY = y
        return true
    }

    /**
     * The finger moved. Returns how many pixels to scroll the list by
     * (positive moves the content up), or 0.
     */
    fun drag(x: Int, y: Int, layout: TemplateLayout): Int {
        if (canScroll && (scrolling || abs(y - startY) > layout.px(TemplateLayout.TOUCH_SLOP_DP))) {
            if (!scrolling) {
                scrolling = true
                pressed = null
            }
            val delta = lastY - y
            lastY = y
            return delta
        }
        lastY = y
        if (pressed != null && layout.hitTest(x, y) != pressed) pressed = null
        return 0
    }

    /** The finger came up. Returns what was tapped, if anything. */
    fun release(x: Int, y: Int, layout: TemplateLayout): TemplateTarget? {
        val down = pressed
        pressed = null
        scrolling = false
        canScroll = false
        return down?.takeIf { layout.hitTest(x, y) == it }
    }

    /** Forgets the finger, for example when a second one lands or the screen changes. */
    fun cancel() {
        pressed = null
        scrolling = false
        canScroll = false
    }
}
