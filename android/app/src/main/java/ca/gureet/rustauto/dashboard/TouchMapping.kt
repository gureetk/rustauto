package ca.gureet.rustauto.dashboard

/**
 * Turns head unit touches into taps on rustauto's own buttons.
 *
 * Touches arrive in the head unit's touch screen coordinates. Most head
 * units report a touch screen that covers the visible area (the video minus
 * its margins), so touches are scaled to it. One that reports the whole
 * video frame as its touch screen sends touches that include the margins;
 * those are shifted by the margin, not scaled ([setVideoFrame]). A tap is a press and a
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

    private var frameWidth = 0
    private var frameHeight = 0
    private var contentLeft = 0
    private var contentTop = 0
    private var contentWidthPx = 0
    private var contentHeightPx = 0

    /**
     * The video frame and where the visible area sits inside it, in video
     * pixels. Used to tell a touch screen that covers the whole frame from
     * one that covers only the visible area.
     */
    fun setVideoFrame(
        frameWidth: Int,
        frameHeight: Int,
        contentLeft: Int,
        contentTop: Int,
        contentWidth: Int,
        contentHeight: Int,
    ) {
        this.frameWidth = frameWidth
        this.frameHeight = frameHeight
        this.contentLeft = contentLeft
        this.contentTop = contentTop
        contentWidthPx = contentWidth
        contentHeightPx = contentHeight
    }

    /** Whether touches cover the whole video frame, margins included. */
    val touchesIncludeMargins: Boolean
        get() = touchWidth > 0 && touchHeight > 0 &&
            touchWidth == frameWidth && touchHeight == frameHeight &&
            (contentWidthPx != frameWidth || contentHeightPx != frameHeight)

    /** Maps a touch x to a [toWidth]-wide visible area. */
    fun mapX(x: Int, toWidth: Int): Int =
        if (touchesIncludeMargins) scale(x - contentLeft, contentWidthPx, toWidth) else scale(x, touchWidth, toWidth)

    /** Maps a touch y to a [toHeight]-high visible area. */
    fun mapY(y: Int, toHeight: Int): Int =
        if (touchesIncludeMargins) scale(y - contentTop, contentHeightPx, toHeight) else scale(y, touchHeight, toHeight)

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
        val cx = mapX(x, contentWidth)
        val cy = mapY(y, contentHeight)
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
