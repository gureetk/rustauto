package ca.gureet.rustauto.dashboard

/**
 * What the head unit's touch coordinates cover: a debug setting for a car
 * whose taps land in the wrong place.
 */
enum class TouchMode {
    /** Decided from the touch screen's size: the whole frame only when it's exactly the frame's size. */
    AUTO,

    /** The shown area (the video minus its margins): touches scale to it. */
    SHOWN,

    /** The whole video frame, margins included: touches scale to the frame and lose the margins. */
    FRAME,

    /**
     * The car's touches are already shown-area pixels, whatever touch screen
     * size it reports: nothing is scaled. For a car whose taps land short of
     * the finger, more so the further right and down.
     */
    PIXELS,
}

/**
 * Turns head unit touches into taps on rustauto's own buttons.
 *
 * Touches arrive in the head unit's touch screen coordinates. Most head
 * units report a touch screen that covers the visible area (the video minus
 * its margins), so touches are scaled to it. One that reports the whole
 * video frame as its touch screen sends touches that include the margins;
 * those are shifted by the margin, not scaled ([setVideoFrame]). [mode]
 * can force either reading, to test a car. A tap is a press and a release
 * on the same button; a press that slides off the button does
 * nothing, as on a phone. Only the first finger counts; gestures on
 * the map go to the car app through
 * [ca.gureet.rustauto.template.MapGestures].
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

    private var pictureLeft = 0
    private var pictureTop = 0
    private var inset = false

    /**
     * The picture is only part of the visible area given to [setVideoFrame],
     * starting [left] and [top] pixels into it, when [inset]. Touches are
     * then mapped to the visible area and counted from the picture's corner.
     */
    fun setPicture(left: Int, top: Int, inset: Boolean) {
        pictureLeft = left
        pictureTop = top
        this.inset = inset
    }

    /** How to read touch coordinates; [TouchMode.AUTO] unless the debug setting says otherwise. */
    var mode = TouchMode.AUTO

    /** Whether touches cover the whole video frame, margins included. */
    val touchesIncludeMargins: Boolean
        get() = when (mode) {
            TouchMode.AUTO -> touchWidth > 0 && touchHeight > 0 &&
                touchWidth == frameWidth && touchHeight == frameHeight &&
                (contentWidthPx != frameWidth || contentHeightPx != frameHeight)
            TouchMode.SHOWN, TouchMode.PIXELS -> false
            TouchMode.FRAME -> frameWidth > 0 && frameHeight > 0
        }

    /**
     * Maps a touch x to a [toWidth]-wide picture. Covering the frame, it's
     * scaled to the frame first (nothing to do when the touch screen is the
     * frame's size), then the left margin comes off.
     */
    fun mapX(x: Int, toWidth: Int): Int {
        val to = if (inset) contentWidthPx else toWidth
        val inArea = when {
            mode == TouchMode.PIXELS -> scale(x, contentWidthPx, to)
            touchesIncludeMargins -> scale(scale(x, touchWidth, frameWidth) - contentLeft, contentWidthPx, to)
            else -> scale(x, touchWidth, to)
        }
        return if (inset) inArea - pictureLeft else inArea
    }

    /** Maps a touch y to a [toHeight]-high picture, as [mapX]. */
    fun mapY(y: Int, toHeight: Int): Int {
        val to = if (inset) contentHeightPx else toHeight
        val inArea = when {
            mode == TouchMode.PIXELS -> scale(y, contentHeightPx, to)
            touchesIncludeMargins -> scale(scale(y, touchHeight, frameHeight) - contentTop, contentHeightPx, to)
            else -> scale(y, touchHeight, to)
        }
        return if (inset) inArea - pictureTop else inArea
    }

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
