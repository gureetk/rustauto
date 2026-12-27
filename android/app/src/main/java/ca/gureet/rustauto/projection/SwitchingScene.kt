package ca.gureet.rustauto.projection

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import ca.gureet.rustauto.LogNames
import ca.gureet.rustauto.carhost.CarTurn
import ca.gureet.rustauto.carhost.VideoSourceChoice
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.VideoGeometry

/**
 * A [CarAppScene] that can switch to another car app mid-session (from the
 * app launcher): the old scene stops and lets go of its app, then a new one
 * starts with the new app on the same layer stack, and is told the video,
 * touch screen and day or night the old one knew. The session and its
 * video stream carry on throughout; the new app's status card covers the
 * map while it starts.
 *
 * Main thread only, except [release].
 */
class SwitchingScene(
    private val context: Context,
    /** The car app to start with; null when no navigation app is installed. */
    first: VideoSourceChoice.CarApp?,
    private val layers: LayerStack,
    private val onCarAppStatus: (String) -> Unit,
    private val onExitToCar: () -> Unit,
    private val onRestartPicture: () -> Unit,
    private val onNavigating: (Boolean) -> Unit,
    private val onTurn: (CarTurn?) -> Unit,
    private val onMapApp: (MapApp) -> Unit = {},
) : Scene {
    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var current: CarAppScene = create(first)
    private var switching = false
    private var stopped = false
    private var pendingStop: (() -> Unit)? = null

    private var video: Pair<VideoGeometry, Int>? = null
    private var touchScreen: Pair<Int, Int>? = null
    private var carNight: Boolean? = null
    private var mapCopy: Pair<Int, Int>? = null

    private fun create(app: VideoSourceChoice.CarApp?) = CarAppScene(
        context,
        app,
        layers,
        onCarAppStatus,
        onExitToCar,
        onRestartPicture,
        onNavigating,
        onTurn,
        onMapApp,
        onSwitchApp = { next -> main.post { switchTo(next) } },
    )

    private var app = first

    override fun onSettingsChanged() {
        if (!stopped && !switching) current.onSettingsChanged()
    }

    override fun onCarChanged(choice: VideoSourceChoice) {
        if (stopped || switching) return
        // A new scene, so that it reads this car's settings.
        restart((choice as? VideoSourceChoice.CarApp))
    }

    private fun switchTo(app: VideoSourceChoice.CarApp) {
        if (stopped || switching) return
        Log.i(TAG, "switching car app to ${LogNames.component(app.component)}")
        restart(app)
    }

    private fun restart(app: VideoSourceChoice.CarApp?) {
        this.app = app
        switching = true
        // The old app's route goes with it, and it can't say so any more.
        onNavigating(false)
        val old = current
        old.stop {
            old.release()
            switching = false
            if (stopped) {
                pendingStop?.invoke()
                pendingStop = null
                return@stop
            }
            val next = create(app)
            current = next
            touchScreen?.let { (w, h) -> next.onTouchScreen(w, h) }
            carNight?.let { next.onCarNight(it) }
            mapCopy?.let { (w, h) -> next.onMapCopy(w, h) }
            video?.let { (geometry, fps) -> next.onVideoStarted(geometry, fps) }
        }
    }

    override fun onVideoStarted(geometry: VideoGeometry, fps: Int) {
        video = geometry to fps
        if (!switching) current.onVideoStarted(geometry, fps)
    }

    override fun onTouchScreen(width: Int, height: Int) {
        touchScreen = width to height
        if (!switching) current.onTouchScreen(width, height)
    }

    override fun onTouch(action: Int, actionIndex: Int, pointers: IntArray, timeMs: Long) {
        if (!switching) current.onTouch(action, actionIndex, pointers, timeMs)
    }

    override fun onKey(code: Int, down: Boolean, longPress: Boolean) {
        if (!switching) current.onKey(code, down, longPress)
    }

    override fun onCarNight(night: Boolean) {
        carNight = night
        if (!switching) current.onCarNight(night)
    }

    override fun onMapCopy(width: Int, height: Int) {
        mapCopy = width to height
        if (!switching) current.onMapCopy(width, height)
    }

    override fun stop(onStopped: () -> Unit) {
        stopped = true
        if (switching) {
            // The old scene is already stopping; finish once it has.
            pendingStop = onStopped
        } else {
            current.stop(onStopped)
        }
    }

    override fun release() {
        current.release()
    }

    private companion object {
        const val TAG = "rustauto"
    }
}
