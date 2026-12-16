package ca.gureet.rustauto.dashboard

/**
 * Turns head unit touches into taps on rustauto's own buttons.
 *
 * Touches arrive in the head unit's touch screen coordinates, which cover
 * the visible area (the video minus its margins). A tap is a press and a
 * release on the same button; a press that slides off the button does
 * nothing, as on a phone. Only the first finger counts; anything else is for
 * the car app in Milestone 5.
 *
 * Pure Kotlin, unit tested on the JVM. Main thread only.
 */
class TouchMapping {
    /** Touch screen size from the head unit; 0 means "same as the visible area". */
    var touchWidth = 0
    var touchHeight = 0

    /** The button under the finger while it's down, drawn as pressed. */
    var pressed: Control? = null
        private set

    /**
     * Handles one touch event: [action] is the wire action (0 press, 1
     * release, 2 drag; others ignored), [x] and [y] the first finger in touch
     * coordinates. [hitTest] finds the button at a point in visible-area
     * pixels ([contentWidth] x [contentHeight]).
     *
     * Returns the control that was tapped, if this event completed a tap.
     */
    fun onTouch(
        action: Int,
        x: Int,
        y: Int,
        contentWidth: Int,
        contentHeight: Int,
        hitTest: (Int, Int) -> Control?,
    ): Control? {
        val cx = scale(x, touchWidth, contentWidth)
        val cy = scale(y, touchHeight, contentHeight)
        return when (action) {
            ACTION_PRESS -> {
                pressed = hitTest(cx, cy)
                null
            }
            ACTION_DRAG -> {
                if (pressed != null && hitTest(cx, cy) != pressed) pressed = null
                null
            }
            ACTION_RELEASE -> {
                val down = pressed
                pressed = null
                down?.takeIf { hitTest(cx, cy) == it }
            }
            else -> null
        }
    }

    /** Forgets a press, for example when the screen layout changes under the finger. */
    fun cancel() {
        pressed = null
    }

    companion object {
        const val ACTION_PRESS = 0
        const val ACTION_RELEASE = 1
        const val ACTION_DRAG = 2

        /** Maps [value] from a [from]-sized axis to a [to]-sized one; [from] 0 means the same size. */
        fun scale(value: Int, from: Int, to: Int): Int {
            if (from <= 0 || from == to) return value
            return (value.toLong() * to / from).toInt()
        }
    }
}
