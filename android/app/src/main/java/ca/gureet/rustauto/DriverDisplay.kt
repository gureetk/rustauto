package ca.gureet.rustauto

import android.content.Context
import android.util.Log
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.VideoGeometry
import ca.gureet.rustauto.projection.DriverDisplayPainter

/** What became of the driver display in a session. */
enum class DriverDisplayState {
    /** Not asked for in this session, or there's no session. */
    OFF,

    /** The car hasn't said yet whether it shows it. */
    WAITING,
    SHOWING,

    /** The car shows something of its own there. */
    HIDDEN,

    /** The car has none for the phone, or refused. */
    UNAVAILABLE,
}

/**
 * The car's second screen, behind the steering wheel, in one session: its own
 * video stream with its own encoder. For now it shows a test picture
 * ([DriverDisplayPainter]), to find out which cars show one and when.
 *
 * Main thread only, except where noted.
 */
class DriverDisplay(
    private val context: Context,
    handle: SessionHandle,
    onError: (String) -> Unit,
) {
    private val layers = LayerStack()

    /** Its callbacks for the Rust event thread are safe to call there. */
    val encoder = VideoEncoder(
        sessionHandle = handle,
        layers = layers,
        // The test picture changes once a second, so this sends very little.
        tuning = { VideoTuning() },
        onFrameSubmitted = {},
        onEncoderError = onError,
        stream = VideoStream.DRIVER_DISPLAY,
    )
    private val painter = DriverDisplayPainter(context.getString(R.string.driver_display_picture_title))
    private var layer: CanvasLayer? = null
    private var geometry: VideoGeometry? = null
    private var claimed = false
    private var route = false

    init {
        describe()
    }

    /** The car shows the stream, laid out as [geometry]. */
    fun onStarted(geometry: VideoGeometry) {
        val content = geometry.content
        val existing = layer
        if (existing == null) {
            val created = CanvasLayer(content.width, content.height, content, painter)
            layer = created
            layers.add(created, LayerStack.Z_BASE)
        } else if (geometry != this.geometry) {
            existing.resize(content.width, content.height, content)
            painter.repaint()
        }
        this.geometry = geometry
    }

    /** Puts on the picture what the car was told: whether rustauto navigates, and whether a route is running. */
    fun showNavigation(claimed: Boolean, route: Boolean) {
        if (claimed == this.claimed && route == this.route) return
        this.claimed = claimed
        this.route = route
        Log.i(TAG, "driver display: navigation ${if (claimed) "claimed" else "not claimed"}, ${if (route) "a route" else "no route"}")
        describe()
    }

    private fun describe() {
        painter.lines = listOf(
            context.getString(if (claimed) R.string.driver_display_picture_claimed else R.string.driver_display_picture_not_claimed),
            context.getString(if (route) R.string.driver_display_picture_route else R.string.driver_display_picture_no_route),
        )
    }

    /** Frees everything. Waits for the encoder, so not on the main thread. */
    fun release() {
        encoder.closeAndJoin()
        layer?.let {
            layers.remove(it)
            it.release()
        }
    }

    private companion object {
        const val TAG = "rustauto"
    }
}
