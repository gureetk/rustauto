package ca.gureet.rustauto

import android.content.Context
import android.util.Log
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.MapMirror
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.compositor.VideoGeometry
import ca.gureet.rustauto.projection.DriverDisplayPainter
import ca.gureet.rustauto.projection.EdgeFadePainter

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

/** What to put on the driver display: a debugging setting. */
enum class DriverDisplayChoice {
    /** Don't ask the car for it. */
    OFF,

    /** [DriverDisplayPainter]'s, to find out what the car shows of it and when. */
    TEST_PICTURE,

    /** A copy of the car app's map from the main screen ([MapMirror]). */
    MAP,
}

/**
 * The car's second screen, behind the steering wheel, in one session: its own
 * video stream with its own encoder. It shows a test picture
 * ([DriverDisplayPainter]) or a copy of the main screen's map ([MapMirror]).
 *
 * Main thread only, except where noted.
 */
class DriverDisplay(
    private val context: Context,
    handle: SessionHandle,
    /** The main screen's layers, which the map is copied from. */
    private val mainLayers: LayerStack,
    /** Told how big a map the copy needs, when it's about to be shown. */
    private val onMapCopy: (width: Int, height: Int) -> Unit,
    private var choice: DriverDisplayChoice,
    onError: (String) -> Unit,
) {
    private val layers = LayerStack()

    /** Its callbacks for the Rust event thread are safe to call there. */
    val encoder = VideoEncoder(
        sessionHandle = handle,
        layers = layers,
        // Unchanged pictures are left out, so a map standing still sends very little.
        tuning = { VideoTuning() },
        onFrameSubmitted = {},
        onEncoderError = onError,
        stream = VideoStream.DRIVER_DISPLAY,
    )
    private val painter = DriverDisplayPainter(
        title = context.getString(R.string.driver_display_picture_title),
        noMap = context.getString(R.string.driver_display_picture_no_map),
    )
    private var mirror: MapMirror? = null

    /** Darkens the map's edges, over the map. */
    private var fade: CanvasLayer? = null
    private val fadePainter = EdgeFadePainter()
    private var showing = false
    private var layer: CanvasLayer? = null
    private var geometry: VideoGeometry? = null
    private var claimed = false
    private var route = false

    init {
        painter.map = choice == DriverDisplayChoice.MAP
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
            val edges = CanvasLayer(content.width, content.height, content, fadePainter)
            fade = edges
            layers.add(edges, LayerStack.Z_STATUS)
        } else if (geometry != this.geometry) {
            existing.resize(content.width, content.height, content)
            painter.repaint()
            fade?.resize(content.width, content.height, content)
            fadePainter.repaint()
        }
        if (mirror == null || geometry != this.geometry) replaceMirror(content)
        this.geometry = geometry
        showing = true
        applyChoice()
    }

    /** The car shows something of its own there, or won't show it at all. */
    fun onHidden() {
        showing = false
        applyChoice()
    }

    /** Shows [next] from the next frame. Turning the display off waits for the next session. */
    fun show(next: DriverDisplayChoice) {
        if (next == choice || next == DriverDisplayChoice.OFF) return
        choice = next
        Log.i(TAG, "driver display: showing the ${if (next == DriverDisplayChoice.MAP) "map" else "test picture"}")
        applyChoice()
    }

    private fun applyChoice() {
        val map = choice == DriverDisplayChoice.MAP
        painter.map = map
        fade?.visible = map
        mirror?.let {
            it.layer.visible = map
            it.wanted = map && showing
            if (it.wanted) onMapCopy(it.width, it.height)
        }
    }

    private fun replaceMirror(area: PixelRect) {
        val old = mirror
        val next = MapMirror(area.width, area.height, area)
        mirror = next
        mainLayers.mirror = next
        layers.add(next.layer, LayerStack.Z_TEMPLATE)
        old?.let {
            layers.remove(it.layer)
            it.release()
        }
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

    /**
     * Frees everything. Waits for the encoder, so not on the main thread, and
     * only once the main screen's encoder is closed: it draws the map's copy.
     */
    fun release() {
        encoder.closeAndJoin()
        layer?.let {
            layers.remove(it)
            it.release()
        }
        fade?.let {
            layers.remove(it)
            it.release()
        }
        mainLayers.mirror = null
        mirror?.let {
            layers.remove(it.layer)
            it.release()
        }
    }

    private companion object {
        const val TAG = "rustauto"
    }
}
