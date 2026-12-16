package ca.gureet.rustauto

/**
 * Callbacks invoked from Rust (`librustauto.so`) on one dedicated event thread.
 *
 * Implementations MUST return quickly without blocking or doing slow I/O /
 * MediaCodec work on the calling thread; hand off to a worker or main thread.
 */
interface RustAutoCallback {
    fun onStateChanged(state: String)
    fun onHeadUnitInfo(name: String, model: String)
    /**
     * Video focus was granted. [marginWidth] and [marginHeight] are the
     * pixels the head unit crops (half on each side); [dpi] is its screen
     * density, or 0 if it didn't say.
     */
    fun onVideoStarted(
        width: Int,
        height: Int,
        fps: Int,
        maxUnacked: Int,
        marginWidth: Int,
        marginHeight: Int,
        dpi: Int,
    )
    fun onKeyframeNeeded()
    fun onVideoPaused()
    fun onVideoWindow(available: Int)
    fun onFrameRejected(reason: String)
    fun onClosed(cause: String)
}
