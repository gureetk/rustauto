package ca.gureet.rustauto.projection

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import ca.gureet.rustauto.LogNames
import ca.gureet.rustauto.R
import ca.gureet.rustauto.carhost.CarAppBridge
import ca.gureet.rustauto.carhost.CarTurn
import ca.gureet.rustauto.carhost.CarApps
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.MapFrame
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.compositor.SurfaceLayer
import ca.gureet.rustauto.compositor.VideoGeometry
import ca.gureet.rustauto.overlay.NavDisplay
import ca.gureet.rustauto.template.CarScreen

/** The map app on the main screen, as the driver display needs to know it. */
data class MapApp(
    /** Null while none is running. */
    val component: ComponentName? = null,
    val night: Boolean = true,
    val navigation: NavDisplay? = null,
)

/**
 * The map a car app draws for the driver display itself: a second
 * [CarAppBridge] to the same app, for its instrument cluster session, with a
 * surface of its own. It has its own zoom and camera, and nothing about the
 * main screen's map changes.
 *
 * Main thread only.
 */
class DriverAppMap(
    private val context: Context,
    private val layers: LayerStack,
    /** Why there's no map yet, to show where it will go. */
    private val onStatus: (String) -> Unit,
) {
    /** What to show: null for nothing. */
    data class Wanted(val component: ComponentName, val geometry: VideoGeometry, val area: PixelRect, val night: Boolean)

    private class Running(var wanted: Wanted, val layer: SurfaceLayer) {
        lateinit var bridge: CarAppBridge

        /** The app has drawn, or a problem says why it won't. */
        var settled = false
    }

    private val main = Handler(Looper.getMainLooper())
    private var running: Running? = null

    /** Bridges that are still letting go of their app, and who waits for them. */
    private var stopping = 0
    private var onAllStopped: (() -> Unit)? = null
    private var stopped = false

    fun show(wanted: Wanted?) {
        if (stopped || wanted == running?.wanted) return
        val current = running
        if (current != null && current.wanted.component != wanted?.component) end(current)
        if (wanted == null) return
        val now = running
        if (now == null) start(wanted) else update(now, wanted)
    }

    private fun start(wanted: Wanted) {
        Log.i(TAG, "driver display: asking ${LogNames.component(wanted.component)} for its own map")
        val content = wanted.geometry.content
        val layer = SurfaceLayer(content.width, content.height, content, statsLabel = "driver display map")
        layer.visible = false
        layers.add(layer, LayerStack.Z_TEMPLATE)
        val next = Running(wanted, layer)
        next.bridge = CarAppBridge(context, wanted.component, listenerFor(next), driverDisplay = true)
        running = next
        // The app needs the screen size and day or night when it starts, so set them first.
        next.bridge.setNight(wanted.night)
        next.bridge.setAreas(wanted.area, wanted.area)
        next.bridge.setSurface(layer.surface, wanted.geometry, wholeSurface(content))
        next.bridge.start()
        main.postDelayed({
            if (running === next && !next.settled) {
                Log.i(TAG, "driver display: no map from the app after ${NO_MAP_MS / 1000} s")
                showStatus(context.getString(R.string.driver_display_no_own_map, CarApps.label(context, wanted.component)))
            }
        }, NO_MAP_MS)
    }

    private fun update(now: Running, wanted: Wanted) {
        val before = now.wanted
        now.wanted = wanted
        now.bridge.setNight(wanted.night)
        now.bridge.setAreas(wanted.area, wanted.area)
        if (wanted.geometry != before.geometry) {
            val content = wanted.geometry.content
            now.layer.resize(content.width, content.height, content)
            now.bridge.setSurface(now.layer.surface, wanted.geometry, wholeSurface(content))
        }
    }

    private fun wholeSurface(content: PixelRect) = MapFrame.of(content.width, content.height)

    private fun end(old: Running) {
        running = null
        old.layer.visible = false
        stopping++
        old.bridge.stop {
            layers.remove(old.layer)
            old.layer.release()
            stopping--
            if (stopping == 0) {
                onAllStopped?.invoke()
                onAllStopped = null
            }
        }
    }

    /** The session is ending. [onStopped] runs once the app has let go of the surface. */
    fun stop(onStopped: () -> Unit) {
        stopped = true
        running?.let { end(it) }
        if (stopping == 0) onStopped() else onAllStopped = onStopped
    }

    private fun showStatus(message: String) = onStatus(message)

    private fun listenerFor(run: Running) = object : CarAppBridge.Listener {
        private val current get() = running === run && !stopped

        override fun onStatus(message: String, problem: Boolean) {
            if (!current) return
            // The last picture of an app that stopped would look like a live map.
            if (problem) {
                run.layer.visible = false
                run.settled = true
            }
            showStatus(message)
        }

        override fun onSurfaceSent() {
            run.layer.notifyNextFrame {
                main.post {
                    if (current && !run.layer.visible) {
                        run.layer.visible = true
                        run.settled = true
                        Log.i(TAG, "driver display: the app's own map is showing")
                    }
                }
            }
        }

        // The main screen's session has the route, the buttons and the messages.
        override fun onNavigation(display: NavDisplay?) = Unit
        override fun onNavigating(active: Boolean) = Unit
        override fun onTurn(turn: CarTurn?) = Unit
        override fun onScreen(screen: CarScreen?) = Unit
        override fun onToast(text: String, long: Boolean) = Unit
    }

    private companion object {
        const val TAG = "rustauto"

        /** An app without a map for this screen starts but never draws. */
        const val NO_MAP_MS = 12_000L
    }
}
