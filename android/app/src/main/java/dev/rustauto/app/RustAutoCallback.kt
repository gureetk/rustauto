package dev.rustauto.app

/**
 * Callbacks invoked from Rust (`librustauto.so`) on one dedicated event thread.
 *
 * Implementations MUST return quickly without blocking or doing slow I/O /
 * MediaCodec work on the calling thread; hand off to a worker or main thread.
 */
interface RustAutoCallback {
    fun onStateChanged(state: String)
    fun onHeadUnitInfo(name: String, model: String)
    fun onVideoStarted(width: Int, height: Int, fps: Int, maxUnacked: Int)
    fun onKeyframeNeeded()
    fun onVideoPaused()
    fun onVideoWindow(available: Int)
    fun onFrameRejected(reason: String)
    fun onClosed(cause: String)
}
