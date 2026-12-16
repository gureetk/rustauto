package ca.gureet.rustauto.projection

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateFormat
import android.util.Log
import ca.gureet.rustauto.carhost.CarAppBridge
import ca.gureet.rustauto.carhost.HostSettings
import ca.gureet.rustauto.carhost.VideoSourceChoice
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.SurfaceLayer
import ca.gureet.rustauto.compositor.VideoGeometry
import ca.gureet.rustauto.dashboard.Control
import ca.gureet.rustauto.dashboard.DashboardFrame
import ca.gureet.rustauto.dashboard.DashboardLayout
import ca.gureet.rustauto.dashboard.DashboardMode
import ca.gureet.rustauto.dashboard.DashboardPainter
import ca.gureet.rustauto.dashboard.PlayerPosition
import ca.gureet.rustauto.dashboard.TouchMapping
import ca.gureet.rustauto.media.MediaAccess
import ca.gureet.rustauto.media.MediaWatcher
import ca.gureet.rustauto.media.NowPlaying
import ca.gureet.rustauto.overlay.NavDisplay
import ca.gureet.rustauto.overlay.OverlayParts

/**
 * What one session shows on the car screen: which layers go into the
 * encoder's [LayerStack] and who draws them.
 *
 * Main thread only, except [release].
 */
interface Scene {
    /** Video (re)started with [geometry]. Called on every start; usually the same geometry. */
    fun onVideoStarted(geometry: VideoGeometry, fps: Int)

    /** The head unit's touch screen is [width] x [height]; touches come in those coordinates. */
    fun onTouchScreen(width: Int, height: Int) {}

    /**
     * A touch on the car screen: [action] as sent by the head unit (0 press,
     * 1 release, 2 drag, 5 and 6 a second finger down and up), [pointers]
     * packed as id, x, y for each finger.
     */
    fun onTouch(action: Int, actionIndex: Int, pointers: IntArray) {}

    /**
     * The session is ending. Tell whoever draws to stop; [onStopped] runs on
     * the main thread once it's safe to free the surfaces.
     */
    fun stop(onStopped: () -> Unit)

    /** Frees the layers' surfaces. Call after [stop] finished and the encoder closed. Any thread. */
    fun release()

    companion object {
        fun create(
            context: Context,
            choice: VideoSourceChoice,
            layers: LayerStack,
            onCarAppStatus: (String) -> Unit,
            onExitToCar: () -> Unit,
        ): Scene = when (choice) {
            VideoSourceChoice.TestPattern -> TestPatternScene(layers)
            is VideoSourceChoice.CarApp -> CarAppScene(context, choice, layers, onCarAppStatus, onExitToCar)
        }
    }
}

/** The Milestone 1 test pattern, drawn through the compositor. */
class TestPatternScene(private val layers: LayerStack) : Scene {
    private val painter = TestPatternPainter()
    private var layer: CanvasLayer? = null
    private var geometry: VideoGeometry? = null

    override fun onVideoStarted(geometry: VideoGeometry, fps: Int) {
        val content = geometry.content
        painter.label = "rustauto  ${geometry.width}x${geometry.height} @ ${fps}fps"
        val existing = layer
        if (existing == null) {
            val created = CanvasLayer(content.width, content.height, content, painter)
            layer = created
            layers.add(created, LayerStack.Z_BASE)
        } else if (geometry != this.geometry) {
            existing.resize(content.width, content.height, content)
        }
        this.geometry = geometry
    }

    override fun stop(onStopped: () -> Unit) {
        layer?.let { layers.remove(it) }
        onStopped()
    }

    override fun release() {
        layer?.release()
    }
}

/**
 * The Milestone 4 dashboard: a car app's surface (Vela Maps' map) filling the
 * visible area, with rustauto's rail, music player and navigation card drawn
 * over it ([DashboardLayout]), and a status card over the map until the app
 * draws its first frame, and again if it stops.
 *
 * The app's surface always covers the whole visible area, so switching
 * between split and full screen never resizes it. Instead the app is told
 * which part of its surface nothing covers (its visible and stable areas),
 * and keeps the vehicle and route there.
 *
 * Taps on the rail and the player's buttons are handled here; the map takes
 * no touches yet (Milestone 5).
 */
class CarAppScene(
    private val context: Context,
    private val app: VideoSourceChoice.CarApp,
    private val layers: LayerStack,
    private val onCarAppStatus: (String) -> Unit,
    private val onExitToCar: () -> Unit,
) : Scene {
    private val main = Handler(Looper.getMainLooper())
    private val statusPainter = StatusCardPainter()
    private val dashboardPainter = DashboardPainter()
    private val touch = TouchMapping()
    private val playerPosition = HostSettings.playerPosition(context)
    private var mode = HostSettings.dashboardMode(context)
    private var appLayer: SurfaceLayer? = null
    private var dashboardLayer: CanvasLayer? = null
    private var statusLayer: CanvasLayer? = null
    private var navigation: NavDisplay? = null
    private var nowPlaying: NowPlaying? = null
    private var media: MediaWatcher? = null
    private var mediaAccess = false
    private var layout: DashboardLayout? = null
    private var bridge: CarAppBridge? = null
    private var geometry: VideoGeometry? = null
    private var statusShowing = true
    private var ticks = 0
    private var stopped = false

    private val bridgeListener = object : CarAppBridge.Listener {
        override fun onStatus(message: String, problem: Boolean) {
            if (stopped) return
            statusPainter.show(app.label, message, problem)
            statusLayer?.visible = true
            statusShowing = true
            render()
            onCarAppStatus("${app.label}: $message")
        }

        override fun onSurfaceSent() {
            if (stopped) return
            // Hide the status card as soon as the app draws into the new surface.
            appLayer?.notifyNextFrame {
                main.post {
                    if (!stopped) {
                        statusLayer?.visible = false
                        statusShowing = false
                        render()
                        onCarAppStatus("${app.label}: running")
                    }
                }
            }
        }

        override fun onNavigation(display: NavDisplay?) {
            if (stopped || display == navigation) return
            val partsChanged = display?.parts != navigation?.parts
            navigation = display
            if (partsChanged) relayout() else render()
        }
    }

    /** Redraws the clock and the track's progress once a second, on the second. */
    private val ticker = object : Runnable {
        override fun run() {
            if (stopped) return
            ticks++
            // Notification access may be granted while connected; pick it up within a few seconds.
            if (!mediaAccess && playerPosition != PlayerPosition.HIDDEN && ticks % ACCESS_CHECK_TICKS == 0 &&
                MediaAccess.granted(context)
            ) {
                startMedia()
            }
            render()
            val now = System.currentTimeMillis()
            main.postDelayed(this, (TICK_MS - now % TICK_MS).coerceAtLeast(MIN_TICK_MS))
        }
    }

    override fun onVideoStarted(geometry: VideoGeometry, fps: Int) {
        if (stopped) return
        val content = geometry.content
        val previous = this.geometry
        this.geometry = geometry
        val surfaceLayer = appLayer
        if (surfaceLayer == null) {
            val created = SurfaceLayer(content.width, content.height, content)
            appLayer = created
            layers.add(created, LayerStack.Z_BASE)
            val status = CanvasLayer(content.width, content.height, content, statusPainter)
            statusLayer = status
            layers.add(status, LayerStack.Z_STATUS)
            val dashboard = CanvasLayer(content.width, content.height, content, dashboardPainter)
            dashboardLayer = dashboard
            layers.add(dashboard, LayerStack.Z_DASHBOARD)
            val newBridge = CarAppBridge(context, app.component, bridgeListener)
            bridge = newBridge
            Log.i(TAG, "dashboard: ${mode.name.lowercase()}, player ${playerPosition.name.lowercase()}")
            logTouchMapping(geometry)
            startMedia()
            relayout()
            main.post(ticker)
            // The app needs the screen size in onAppCreate, so set the surface first.
            newBridge.setSurface(created.surface, geometry)
            newBridge.start()
        } else if (geometry != previous) {
            surfaceLayer.resize(content.width, content.height, content)
            statusLayer?.resize(content.width, content.height, content)
            dashboardLayer?.resize(content.width, content.height, content)
            relayout()
            bridge?.setSurface(surfaceLayer.surface, geometry)
        }
    }

    override fun onTouchScreen(width: Int, height: Int) {
        touch.touchWidth = width
        touch.touchHeight = height
        geometry?.let { logTouchMapping(it) }
    }

    override fun onTouch(action: Int, actionIndex: Int, pointers: IntArray) {
        if (stopped) return
        val current = layout ?: return
        if (action == ACTION_POINTER_DOWN) {
            // Two fingers aren't a tap on a button.
            touch.cancel()
            render()
            return
        }
        val x = pointers.getOrNull(1) ?: return
        val y = pointers.getOrNull(2) ?: return
        val before = touch.pressed
        val tapped = touch.onTouch(action, x, y, current.width, current.height) { px, py ->
            current.hitTest(px, py, withPlayer = nowPlaying != null)
        }
        if (touch.pressed != before) render()
        tapped?.let { perform(it) }
    }

    private fun perform(control: Control) {
        Log.i(TAG, "car screen tap: ${control.name.lowercase()}")
        when (control) {
            Control.MAPS -> setMode(DashboardMode.FULL)
            Control.MUSIC -> setMode(DashboardMode.SPLIT)
            Control.TOGGLE -> setMode(if (mode == DashboardMode.FULL) DashboardMode.SPLIT else DashboardMode.FULL)
            Control.PLAY_PAUSE -> media?.playPause()
            Control.NEXT -> media?.next()
            Control.EXIT -> onExitToCar()
        }
    }

    private fun setMode(next: DashboardMode) {
        if (playerPosition == PlayerPosition.HIDDEN || next == mode) return
        mode = next
        HostSettings.saveDashboardMode(context, next)
        relayout()
    }

    private fun startMedia() {
        // No player, no need to follow the phone's media.
        if (playerPosition == PlayerPosition.HIDDEN) return
        val watcher = media ?: MediaWatcher(context) { playing -> onNowPlaying(playing) }.also { media = it }
        mediaAccess = watcher.start()
    }

    private fun onNowPlaying(playing: NowPlaying?) {
        if (stopped) return
        val hadMedia = nowPlaying != null
        nowPlaying = playing
        if (hadMedia != (playing != null)) relayout() else render()
    }

    /**
     * Lays out the dashboard for the current screen, mode and contents, and
     * tells the app which part of its map nothing covers.
     */
    private fun relayout() {
        val geom = geometry ?: return
        val content = geom.content
        val next = DashboardLayout.compute(
            width = content.width,
            height = content.height,
            dpi = geom.dpi,
            mode = mode,
            player = playerPosition,
            parts = navigation?.parts ?: OverlayParts(guidance = false),
            hasMedia = nowPlaying != null,
        )
        if (next != layout) {
            // Buttons may have moved under the finger.
            touch.cancel()
            layout = next
            statusPainter.setArea(next.map)
            // The cards stay put while navigating, so the stable area is the visible one.
            bridge?.setAreas(visible = next.clear, stable = next.clear)
        }
        render()
    }

    /** Hands the painter what to draw now. */
    private fun render() {
        if (stopped) return
        val current = layout ?: return
        val playing = nowPlaying
        val position = playing?.position?.at(SystemClock.elapsedRealtime())?.let { it / 1000 * 1000 } ?: 0L
        dashboardPainter.show(
            DashboardFrame(
                layout = current,
                navigation = navigation.takeIf { !statusShowing },
                media = playing,
                positionMs = position,
                mediaAccess = mediaAccess,
                clock = clock(),
                pressed = touch.pressed,
            ),
        )
    }

    private fun clock(): String {
        val pattern = if (DateFormat.is24HourFormat(context)) "H:mm" else "h:mm"
        return DateFormat.format(pattern, System.currentTimeMillis()).toString()
    }

    private fun logTouchMapping(geom: VideoGeometry) {
        val content = geom.content
        Log.i(
            TAG,
            "touch: head unit ${touch.touchWidth}x${touch.touchHeight} -> visible area ${content.width}x${content.height}",
        )
    }

    override fun stop(onStopped: () -> Unit) {
        stopped = true
        main.removeCallbacks(ticker)
        media?.stop()
        media = null
        val current = bridge
        if (current == null) {
            removeLayers()
            onStopped()
            return
        }
        current.stop {
            removeLayers()
            onStopped()
        }
    }

    private fun removeLayers() {
        appLayer?.let { layers.remove(it) }
        statusLayer?.let { layers.remove(it) }
        dashboardLayer?.let { layers.remove(it) }
    }

    override fun release() {
        appLayer?.release()
        statusLayer?.release()
        dashboardLayer?.release()
    }

    private companion object {
        const val TAG = "rustauto"
        const val ACTION_POINTER_DOWN = 5
        const val TICK_MS = 1000L
        const val MIN_TICK_MS = 50L
        const val ACCESS_CHECK_TICKS = 5
    }
}
