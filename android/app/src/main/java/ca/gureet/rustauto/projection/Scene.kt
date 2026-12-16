package ca.gureet.rustauto.projection

import android.content.Context
import android.os.Handler
import android.os.Looper
import ca.gureet.rustauto.carhost.CarAppBridge
import ca.gureet.rustauto.carhost.VideoSourceChoice
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.SurfaceLayer
import ca.gureet.rustauto.compositor.VideoGeometry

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
 * A car app's surface (Vela Maps' map) filling the visible area, with a status
 * card on top until the app draws its first frame, and again if it stops.
 */
class CarAppScene(
    private val context: Context,
    private val app: VideoSourceChoice.CarApp,
    private val layers: LayerStack,
    private val onCarAppStatus: (String) -> Unit,
) : Scene {
    private val main = Handler(Looper.getMainLooper())
    private val statusPainter = StatusCardPainter()
    private var appLayer: SurfaceLayer? = null
    private var statusLayer: CanvasLayer? = null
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
    }

    override fun onVideoStarted(geometry: VideoGeometry, fps: Int) {
        if (stopped) return
        val content = geometry.content
        val surfaceLayer = appLayer
        if (surfaceLayer == null) {
            val created = SurfaceLayer(content.width, content.height, content)
            appLayer = created
            layers.add(created, LayerStack.Z_BASE)
            val status = CanvasLayer(content.width, content.height, content, statusPainter)
            statusLayer = status
            layers.add(status, LayerStack.Z_STATUS)
            val newBridge = CarAppBridge(context, app.component, bridgeListener)
            bridge = newBridge
            // The app needs the screen size in onAppCreate, so set the surface first.
            newBridge.setSurface(created.surface, geometry)
            newBridge.start()
        } else if (geometry != this.geometry) {
            surfaceLayer.resize(content.width, content.height, content)
            statusLayer?.resize(content.width, content.height, content)
            bridge?.setSurface(surfaceLayer.surface, geometry)
        }
        this.geometry = geometry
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
            statusLayer?.let { layers.remove(it) }
            onStopped()
        }
    }

    override fun release() {
        appLayer?.release()
        statusLayer?.release()
    }
}
