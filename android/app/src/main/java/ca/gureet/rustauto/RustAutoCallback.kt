package ca.gureet.rustauto

/**
 * Callbacks invoked from Rust (`librustauto.so`) on one dedicated event thread.
 *
 * Implementations MUST return quickly without blocking or doing slow I/O /
 * MediaCodec work on the calling thread; hand off to a worker or main thread.
 */
interface RustAutoCallback {
    fun onStateChanged(state: String)
    /**
     * The head unit described itself. [touchWidth] x [touchHeight] is its
     * touch screen, in the coordinates [onTouch] uses; 0 x 0 without one.
     * [identity] tells this car from others and holds its serial number:
     * never log it.
     */
    fun onHeadUnitInfo(name: String, model: String, identity: String, touchWidth: Int, touchHeight: Int)

    /**
     * A touch on the car screen. [action] is the head unit's action (0 press,
     * 1 release, 2 drag, 5 and 6 another finger down and up), [actionIndex]
     * the finger it's about, and [pointers] every finger down, packed as id,
     * x, y.
     */
    fun onTouch(action: Int, actionIndex: Int, pointers: IntArray)

    /**
     * A steering wheel key the session bound went down ([down]) or up:
     * [code] is its Android `KeyEvent` key code. [longPress] is the head
     * unit saying it's being held.
     */
    fun onKey(code: Int, down: Boolean, longPress: Boolean)

    /**
     * The car switched between day and night ([night] true), from its light
     * sensor or headlights, or reported it for the first time. Head units
     * that don't report night mode never call this.
     */
    fun onNightMode(night: Boolean)
    /**
     * Video focus was granted. [marginWidth] and [marginHeight] are the
     * pixels the head unit crops, [marginLeft] of them on the left and
     * [marginTop] at the top; [dpi] is its screen density, or 0 if it
     * didn't say. [h265] is whether it set up for H.265 rather than H.264.
     */
    fun onVideoStarted(
        width: Int,
        height: Int,
        fps: Int,
        maxUnacked: Int,
        marginWidth: Int,
        marginHeight: Int,
        marginLeft: Int,
        marginTop: Int,
        dpi: Int,
        h265: Boolean,
    )
    fun onKeyframeNeeded()
    fun onVideoPaused()

    /**
     * The car switched to its own screen: by itself (for a call, say),
     * because the driver chose it, or because rustauto asked
     * ([RustAuto.nativeExitToCar]). [transient] if it says that's only for a
     * moment. [onVideoStarted] follows when it shows rustauto again.
     */
    fun onCarScreen(transient: Boolean)
    fun onVideoWindow(available: Int)

    /**
     * A frame wasn't sent. That's [isError] only if there were too many on
     * their way; otherwise the car had just taken its screen back.
     */
    fun onFrameRejected(isError: Boolean, reason: String)

    /**
     * How many pixels in from each side of the driver display's shown picture
     * the car may cover with its gauges; 0 if it doesn't say. Comes before
     * each [onDriverDisplayStarted].
     */
    fun onDriverDisplayCovered(left: Int, top: Int, right: Int, bottom: Int)

    /**
     * The car shows the driver display's stream, the one behind the steering
     * wheel. The arguments are [onVideoStarted]'s.
     */
    fun onDriverDisplayStarted(
        width: Int,
        height: Int,
        fps: Int,
        maxUnacked: Int,
        marginWidth: Int,
        marginHeight: Int,
        marginLeft: Int,
        marginTop: Int,
        dpi: Int,
        h265: Boolean,
    )
    fun onDriverDisplayKeyframeNeeded()

    /** The car shows something of its own on the driver display. */
    fun onDriverDisplayPaused()
    fun onDriverDisplayWindow(available: Int)

    /** Like [onFrameRejected], for the driver display. */
    fun onDriverDisplayFrameRejected(isError: Boolean, reason: String)

    /** The car has no driver display for the phone, or refused it. The log says why. */
    fun onDriverDisplayUnavailable()

    /** The session is over. [end] is a [SessionEnd.code]; [cause] says why, for display and logs. */
    fun onClosed(end: Int, cause: String)
}
