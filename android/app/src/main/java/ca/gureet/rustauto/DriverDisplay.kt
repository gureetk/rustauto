package ca.gureet.rustauto

import android.content.Context
import android.util.Log
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.MapMirror
import ca.gureet.rustauto.compositor.PictureSettings
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.compositor.VideoGeometry
import ca.gureet.rustauto.projection.CoveredEdges
import ca.gureet.rustauto.projection.DriverAppMap
import ca.gureet.rustauto.projection.DriverDisplayPainter
import ca.gureet.rustauto.projection.DriverMapLayout
import ca.gureet.rustauto.projection.MapApp
import ca.gureet.rustauto.projection.TripPill
import ca.gureet.rustauto.projection.TripPillPainter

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

    /** The map the car app draws for this screen itself ([DriverAppMap]). */
    APP_MAP,
}

/** The driver display's settings. */
data class DriverDisplayOptions(
    val choice: DriverDisplayChoice,
    /** Show the next turn, the time and distance left and the arrival over the app's own map. */
    val tripPill: Boolean,
    /** Where on the screen the picture goes. */
    val picture: PictureSettings = PictureSettings(),
)

/**
 * The car's second screen, behind the steering wheel, in one session: its own
 * video stream with its own encoder. It shows a test picture
 * ([DriverDisplayPainter]), a copy of the main screen's map ([MapMirror]) or
 * the map the app draws for it ([DriverAppMap]).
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
    private var options: DriverDisplayOptions,
    /** Its picture failed and restarting it hasn't helped. Called on the encoder's thread. */
    onGaveUp: () -> Unit,
) {
    private val layers = LayerStack()

    /** Its callbacks for the Rust event thread are safe to call there. */
    val encoder = VideoEncoder(
        sessionHandle = handle,
        layers = layers,
        // Unchanged pictures are left out, so a map standing still sends very little.
        tuning = { VideoTuning() },
        onFrameSubmitted = {},
        onGaveUp = onGaveUp,
        stream = VideoStream.DRIVER_DISPLAY,
    )
    private val painter = DriverDisplayPainter(
        title = context.getString(R.string.driver_display_picture_title),
        noMap = context.getString(R.string.driver_display_picture_no_map),
    )
    private var mirror: MapMirror? = null

    /** The next turn and the arrival, over the app's own map. */
    private var pill: CanvasLayer? = null
    private val pillPainter = TripPillPainter(context.resources.getFont(R.font.google_sans_flex_medium))
    private val appMap = DriverAppMap(context, layers) { painter.noMap = it }
    private var mapApp = MapApp()
    private var covered = CoveredEdges()
    private var showing = false
    private var layer: CanvasLayer? = null
    private var geometry: VideoGeometry? = null
    /** The geometry and covered edges as the car gave them, before the picture settings. */
    private var car: Pair<VideoGeometry, CoveredEdges>? = null
    private var claimed = false
    private var route = false

    init {
        painter.map = options.choice != DriverDisplayChoice.TEST_PICTURE
        describe()
    }

    /** The car shows the stream, laid out as [geometry], and may cover its [covered] edges. */
    fun onStarted(geometry: VideoGeometry, covered: CoveredEdges) {
        car = geometry to covered
        layOut(geometry, covered)
        showing = true
        applyChoice()
    }

    private fun layOut(carGeometry: VideoGeometry, carCovered: CoveredEdges) {
        val geometry = options.picture.applyTo(carGeometry)
        // What the car covers counts from its own edges, so less of it reaches a picture set in from them.
        val shown = carGeometry.content
        val used = geometry.content
        val covered = CoveredEdges(
            left = (carCovered.left - (used.left - shown.left)).coerceAtLeast(0),
            top = (carCovered.top - (used.top - shown.top)).coerceAtLeast(0),
            right = (carCovered.right - (shown.right - used.right)).coerceAtLeast(0),
            bottom = (carCovered.bottom - (shown.bottom - used.bottom)).coerceAtLeast(0),
        )
        this.covered = covered
        val content = geometry.content
        val existing = layer
        if (existing == null) {
            val created = CanvasLayer(content.width, content.height, content, painter)
            layer = created
            layers.add(created, LayerStack.Z_BASE)
            val trip = CanvasLayer(content.width, content.height, content, pillPainter)
            pill = trip
            layers.add(trip, LayerStack.Z_STATUS)
        } else if (geometry != this.geometry) {
            existing.resize(content.width, content.height, content)
            painter.repaint()
            pill?.resize(content.width, content.height, content)
            pillPainter.repaint()
        }
        if (mirror == null || geometry != this.geometry) replaceMirror(content)
        this.geometry = geometry
    }

    /** The car shows something of its own there, or won't show it at all. */
    fun onHidden() {
        showing = false
        applyChoice()
    }

    /** Applies [next] from the next frame. Turning the display off waits for the next session. */
    fun show(next: DriverDisplayOptions) {
        if (next == options || next.choice == DriverDisplayChoice.OFF) return
        val moved = next.picture != options.picture
        options = next
        if (moved) car?.let { (geometry, covered) -> if (layer != null) layOut(geometry, covered) }
        Log.i(
            TAG,
            "driver display: ${next.choice.name.lowercase()}, trip details ${if (next.tripPill) "shown" else "left out"}",
        )
        applyChoice()
    }

    /** Which map app runs on the main screen, its theme or its turn data changed. */
    fun onMapApp(app: MapApp) {
        mapApp = app
        showAppMap()
    }

    private fun applyChoice() {
        val copy = options.choice == DriverDisplayChoice.MAP
        painter.map = options.choice != DriverDisplayChoice.TEST_PICTURE
        mirror?.let {
            it.layer.visible = copy
            it.wanted = copy && showing
            if (it.wanted) onMapCopy(it.width, it.height)
        }
        showAppMap()
    }

    /** Starts, updates or stops the app's own map. While the car shows something else, the app needn't draw it. */
    private fun showAppMap() {
        val wanted = options.choice == DriverDisplayChoice.APP_MAP
        if (!wanted) painter.noMap = context.getString(R.string.driver_display_picture_no_map)
        val geometry = geometry
        val app = mapApp.component
        if (!wanted || !showing || geometry == null || app == null) {
            pillPainter.show(null, null)
            appMap.show(null)
            return
        }
        val trip = if (options.tripPill) TripPill.of(mapApp.navigation) else null
        val layout = DriverMapLayout.of(geometry.content.width, geometry.content.height, covered, pill = trip != null)
        pillPainter.show(trip, layout, mapApp.night)
        appMap.show(DriverAppMap.Wanted(app, geometry, layout.map, mapApp.night))
    }

    /**
     * The session is ending: tells the app to stop drawing its map.
     * [onStopped] runs on the main thread once it has.
     */
    fun stop(onStopped: () -> Unit) {
        pillPainter.show(null, null)
        appMap.stop(onStopped)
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
     * Frees everything. Call after [stop] finished. Waits for the encoder, so not on the main thread, and
     * only once the main screen's encoder is closed: it draws the map's copy.
     */
    fun release() {
        encoder.closeAndJoin()
        layer?.let {
            layers.remove(it)
            it.release()
        }
        pill?.let {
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
