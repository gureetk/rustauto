package ca.gureet.rustauto.projection

import android.content.Context
import android.os.Handler
import android.os.Looper
import ca.gureet.rustauto.carhost.CarAppBridge
import ca.gureet.rustauto.carhost.VideoSourceChoice
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.compositor.SurfaceLayer
import ca.gureet.rustauto.compositor.VideoGeometry
import ca.gureet.rustauto.overlay.NavDisplay
import ca.gureet.rustauto.overlay.OverlayLayout
import ca.gureet.rustauto.overlay.TurnCardPainter

/**
 * What one session shows on the car screen: which layers go into the
 * encoder's [LayerStack] and who draws them.
 *
 * Main thread only, except [release].
 */
interface Scene {
    /** Video (re)started with [geometry]. Called on every start; usually the same geometry. */
    fun onVideoStarted(geometry: VideoGeometry, fps: Int)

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
        ): Scene = when (choice) {
            VideoSourceChoice.TestPattern -> TestPatternScene(layers)
            is VideoSourceChoice.CarApp -> CarAppScene(context, choice, layers, onCarAppStatus)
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
 * A car app's surface (Vela Maps' map) filling the visible area, the turn
 * cards from its navigation template above it, and a status card on top until
 * the app draws its first frame, and again if it stops.
 *
 * While turn cards show, the app is told which part of its surface they leave
 * clear (its visible and stable areas), so it keeps the vehicle in view.
 */
class CarAppScene(
    private val context: Context,
    private val app: VideoSourceChoice.CarApp,
    private val layers: LayerStack,
    private val onCarAppStatus: (String) -> Unit,
) : Scene {
    private val main = Handler(Looper.getMainLooper())
    private val statusPainter = StatusCardPainter()
    private val turnCardPainter = TurnCardPainter()
    private var appLayer: SurfaceLayer? = null
    private var overlayLayer: CanvasLayer? = null
    private var statusLayer: CanvasLayer? = null
    private var navigation: NavDisplay? = null
    private var bridge: CarAppBridge? = null
    private var geometry: VideoGeometry? = null
    private var stopped = false

    private val bridgeListener = object : CarAppBridge.Listener {
        override fun onStatus(message: String, problem: Boolean) {
            if (stopped) return
            statusPainter.show(app.label, message, problem)
            statusLayer?.visible = true
            onCarAppStatus("${app.label}: $message")
        }

        override fun onSurfaceSent() {
            if (stopped) return
            // Hide the status card as soon as the app draws into the new surface.
            appLayer?.notifyNextFrame {
                main.post {
                    if (!stopped) {
                        statusLayer?.visible = false
                        onCarAppStatus("${app.label}: running")
                    }
                }
            }
        }

        override fun onNavigation(display: NavDisplay?) {
            if (stopped || display == navigation) return
            navigation = display
            updateOverlay()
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
            val overlay = CanvasLayer(content.width, content.height, content, turnCardPainter)
            overlayLayer = overlay
            layers.add(overlay, LayerStack.Z_OVERLAY)
            val status = CanvasLayer(content.width, content.height, content, statusPainter)
            statusLayer = status
            layers.add(status, LayerStack.Z_STATUS)
            val newBridge = CarAppBridge(context, app.component, bridgeListener)
            bridge = newBridge
            updateOverlay()
            // The app needs the screen size in onAppCreate, so set the surface first.
            newBridge.setSurface(created.surface, geometry)
            newBridge.start()
        } else if (geometry != previous) {
            surfaceLayer.resize(content.width, content.height, content)
            overlayLayer?.resize(content.width, content.height, content)
            statusLayer?.resize(content.width, content.height, content)
            updateOverlay()
            bridge?.setSurface(surfaceLayer.surface, geometry)
        }
    }

    /**
     * Lays out the turn cards for the current screen, hands them to the
     * painter, and tells the app which part of its map they leave clear.
     */
    private fun updateOverlay() {
        val geom = geometry ?: return
        val content = geom.content
        val display = navigation
        val layout = display?.let { OverlayLayout.compute(content.width, content.height, geom.dpi, it.parts) }
        turnCardPainter.show(display, layout)
        val clear = layout?.unobstructed ?: PixelRect(0, 0, content.width, content.height)
        // The cards stay put while navigating, so the stable area is the visible one.
        bridge?.setAreas(visible = clear, stable = clear)
    }

    override fun stop(onStopped: () -> Unit) {
        stopped = true
        val current = bridge
        if (current == null) {
            onStopped()
            return
        }
        current.stop {
            appLayer?.let { layers.remove(it) }
            overlayLayer?.let { layers.remove(it) }
            statusLayer?.let { layers.remove(it) }
            onStopped()
        }
    }

    override fun release() {
        appLayer?.release()
        overlayLayer?.release()
        statusLayer?.release()
    }
}
