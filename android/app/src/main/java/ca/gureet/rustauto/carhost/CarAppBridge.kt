@file:SuppressLint("RestrictedApi")

package ca.gureet.rustauto.carhost

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.car.app.AppInfo
import androidx.car.app.FailureResponse
import androidx.car.app.HandshakeInfo
import androidx.car.app.IAppManager
import androidx.car.app.ICarApp
import androidx.car.app.IOnDoneCallback
import androidx.car.app.ISurfaceCallback
import androidx.car.app.OnDoneCallback
import androidx.car.app.SessionInfo
import androidx.car.app.SessionInfoIntentEncoder
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.OnCheckedChangeDelegate
import androidx.car.app.model.OnClickDelegate
import androidx.car.app.model.OnItemVisibilityChangedDelegate
import androidx.car.app.model.OnSelectedDelegate
import androidx.car.app.model.SearchCallbackDelegate
import androidx.car.app.model.Template
import androidx.car.app.model.TemplateWrapper
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.Trip
import androidx.car.app.serialization.Bundleable
import androidx.car.app.versioning.CarAppApiLevels
import ca.gureet.rustauto.LogNames
import ca.gureet.rustauto.compositor.MapFrame
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.compositor.VideoGeometry
import ca.gureet.rustauto.overlay.NavDisplay
import ca.gureet.rustauto.template.CarScreen
import ca.gureet.rustauto.template.MapGesture
import ca.gureet.rustauto.template.TemplateTap
import java.util.UUID
import kotlin.math.min

/**
 * rustauto's side of the Car App Library host protocol, for one car app (a
 * navigation app such as Vela Maps). It plays the part Android Auto normally
 * plays: binds to the app's `CarAppService`, completes the handshake, drives
 * its lifecycle and hands it the surface to draw its map into.
 *
 * Order, each step waiting for the app's reply:
 * bind → getAppInfo → onHandshakeCompleted (the app's HostValidator runs
 * here) → onAppCreate → onAppStart → onAppResume → getManager("app") →
 * getTemplate. When the app registers a surface callback and [setSurface]
 * has been called, the app gets the surface plus its visible and stable
 * areas ([setAreas]: the part of the map the turn cards leave clear).
 *
 * Each time the app invalidates, the bridge fetches its template. Every
 * template becomes a [CarScreen] for rustauto to draw ([Listener.onScreen]):
 * its buttons, lists, search and messages. A `NavigationTemplate` (plus the
 * app's `updateTrip` data) also becomes a [NavDisplay] for the turn cards
 * ([Listener.onNavigation]). Taps on the screen come back through [perform],
 * which calls the template's listeners in the app, as Android Auto does.
 *
 * If the app's process dies, Android restarts it (the binding uses
 * `BIND_AUTO_CREATE`) and the bridge runs the handshake again. An app that
 * hasn't sent its first template [START_TIMEOUT_MS] after binding is
 * reported as not answering; if it answers later after all, it carries on.
 *
 * Gestures on the map go to the app too ([sendMapGesture]). One bridge hosts
 * one app; switching apps makes a new one.
 *
 * Main thread only. Binder callbacks are posted to the main thread.
 */
class CarAppBridge(
    private val context: Context,
    private val target: ComponentName,
    private val listener: Listener,
    /** Host the app's session for the instrument cluster, the driver display, instead of the main screen's. */
    private val driverDisplay: Boolean = false,
) {
    interface Listener {
        /** Progress or a problem, for the car screen and the phone UI. Main thread. */
        fun onStatus(message: String, problem: Boolean)

        /** The app was just given the surface and should draw into it. Main thread. */
        fun onSurfaceSent()

        /**
         * What the turn-card overlay should show, or null to hide it. Called
         * whenever the app updates its template or trip, often with the same
         * content. Main thread.
         */
        fun onNavigation(display: NavDisplay?)

        /** The app started or stopped navigating a route, or stopped altogether. Main thread. */
        fun onNavigating(active: Boolean)

        /** The next turn of the app's route changed, or there's none (null). Main thread. */
        fun onTurn(turn: CarTurn?)

        /**
         * The app's current screen, or null when it has none (it stopped).
         * Called after every template fetch, often with an equal screen.
         * Main thread.
         */
        fun onScreen(screen: CarScreen?)

        /** The app asked for a toast ([long] for `LENGTH_LONG`). Main thread. */
        fun onToast(text: String, long: Boolean)
    }

    private val main = Handler(Looper.getMainLooper())

    /** A new id for each bridge, so that a new one never gets the session an old one is leaving. */
    private val sessionInfo =
        if (driverDisplay) SessionInfo(SessionInfo.DISPLAY_TYPE_CLUSTER, UUID.randomUUID().toString()) else null

    private var bound = false
    private var stopped = false
    private var rebinds = 0

    /** The app hasn't started in time: it may hang without its process dying, which Android wouldn't report. */
    private val startTimeout = Runnable {
        if (stopped) return@Runnable
        log("no first template in ${START_TIMEOUT_MS / 1000} s, ${if (connection == null) "not bound" else "bound"}")
        listener.onStatus("${label()} isn't answering. Force stop it on the phone to restart it.", true)
    }

    // Per connection; reset when the app's process goes away.
    private var connection: Connection? = null

    private var surface: Surface? = null
    private var geometry: VideoGeometry? = null

    /** What the app is told about its surface. */
    private data class SurfaceSize(val width: Int, val height: Int, val dpi: Int)

    private var surfaceSize: SurfaceSize? = null

    /** Day or night for the app's map and screens; null follows the phone's theme. */
    private var night: Boolean? = null

    // Surface coordinates; null means the whole surface.
    private var visibleArea: PixelRect? = null
    private var stableArea: PixelRect? = null

    private val content = AppContent(context)
    private val reader = NavigationReader(context, content)
    private val templates = TemplateReader(context, content, target.packageName)
    private var lastNavigationLog: String? = null
    private var lastScreenLog: String? = null

    /** One binding's worth of state. A new one replaces it on reconnect. */
    private inner class Connection(val app: ICarApp) {
        var appManager: IAppManager? = null
        var surfaceCallback: ISurfaceCallback? = null
        var created = false
        var sentSize: SurfaceSize? = null
        var sentVisible: Rect? = null
        var sentStable: Rect? = null
        var lastTemplate: String? = null
        var template: Template? = null
        var handles: TemplateHandles? = null
        var navigating = false
        var trip: Trip? = null
        val alive get() = connection === this && !stopped
    }

    private val events: HostBinders.Events = object : HostBinders.Events {
        override fun startCarApp(intent: Intent?) = post { log("app called startCarApp(${intent?.action}), ignored") }

        override fun getHost(type: String?): IBinder? {
            val binder = when (type) {
                "app" -> appHost
                "navigation" -> navigationHost
                "car" -> carHost
                else -> null
            }
            post { log("app asked for host service \"$type\"" + if (binder == null) " (not provided)" else "") }
            return binder
        }

        override fun finish() = post {
            log("app called finish()")
            listener.onStatus("${label()} closed itself", true)
        }

        override fun invalidate() = post { connection?.let { conn -> guarded("getTemplate") { fetchTemplate(conn) } } }

        override fun showToast(text: CharSequence?, duration: Int) = post {
            log("app toast (${text?.length ?: 0} characters)")
            val shown = text?.toString()?.trim().orEmpty()
            if (shown.isNotEmpty() && !stopped) listener.onToast(shown, long = duration == TOAST_LONG)
        }

        override fun setSurfaceCallback(callback: ISurfaceCallback?) = post { onSurfaceCallback(callback) }

        override fun other(call: String) = post { log("app called $call") }

        override fun navigationStarted() = post {
            log("app called navigationStarted")
            connection?.let { conn ->
                conn.navigating = true
                listener.onNavigating(true)
                publishNavigation(conn)
                publishTurn(conn)
            }
        }

        override fun navigationEnded() = post {
            log("app called navigationEnded")
            connection?.let { conn ->
                conn.navigating = false
                listener.onNavigating(false)
                conn.trip = null
                publishNavigation(conn)
            }
        }

        override fun updateTrip(trip: Bundleable?) = post { onTrip(trip) }
    }

    private val carHost = HostBinders.CarHost(events)
    private val appHost = HostBinders.AppHost(events)
    private val navigationHost = HostBinders.NavigationHost(events)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (stopped) return
            log("bound to ${LogNames.component(name)}")
            val conn = Connection(ICarApp.Stub.asInterface(service))
            connection = conn
            guarded("getAppInfo") { requestAppInfo(conn) }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            if (stopped) return
            log("app process went away; Android will restart it")
            connection = null
            listener.onNavigation(null)
            listener.onNavigating(false)
            listener.onScreen(null)
            listener.onStatus("${label()} stopped, restarting it…", true)
            watchStart()
        }

        override fun onBindingDied(name: ComponentName) {
            if (stopped) return
            log("binding died")
            connection = null
            listener.onNavigation(null)
            listener.onNavigating(false)
            listener.onScreen(null)
            unbind()
            if (rebinds < MAX_REBINDS) {
                rebinds++
                listener.onStatus("${label()} stopped, reconnecting…", true)
                main.postDelayed({ if (!stopped) bind() }, REBIND_DELAY_MS)
            } else {
                listener.onStatus("${label()} keeps stopping. Check it works on the phone.", true)
            }
        }

        override fun onNullBinding(name: ComponentName) {
            log("the app returned no binder from onBind")
            main.removeCallbacks(startTimeout)
            // Android keeps even a refused connection until it's unbound.
            unbind()
            listener.onStatus("${label()} refused to connect", true)
        }
    }

    fun start() {
        log("hosting ${LogNames.component(target)} as ${context.packageName}, host API level ${CarAppApiLevels.getLatest()}")
        listener.onStatus("Starting ${label()}…", false)
        bind()
    }

    /**
     * Gives the app [surface] to draw into, sized for [geometry]'s visible
     * area, or bigger if [frame] says so. The app is still told that the
     * screen is the visible area. Call again if either changes.
     */
    fun setSurface(surface: Surface, geometry: VideoGeometry, frame: MapFrame) {
        if (stopped) return
        this.surface = surface
        this.surfaceSize = SurfaceSize(frame.width, frame.height, geometry.dpi)
        val old = this.geometry
        this.geometry = geometry
        val conn = connection ?: return
        if (conn.created && old != null && old != geometry) {
            guarded("onConfigurationChanged") {
                conn.app.onConfigurationChanged(carConfiguration(geometry), done(conn, "onConfigurationChanged"))
            }
        }
        sendSurfaceIfReady(conn)
    }

    /**
     * Tells the app it's day or night on the car screen (`CarContext.isDarkMode()`
     * reads it from the configuration's night bits), so its map and screens
     * match rustauto's theme. Sent as a configuration change once the app
     * is created; before that it goes in `onAppCreate`.
     */
    fun setNight(night: Boolean) {
        if (stopped || this.night == night) return
        this.night = night
        log("car screen is ${if (night) "night" else "day"}")
        val conn = connection ?: return
        val geom = geometry ?: return
        if (!conn.created) return
        guarded("onConfigurationChanged") {
            conn.app.onConfigurationChanged(carConfiguration(geom), done(conn, "onConfigurationChanged"))
        }
    }

    /**
     * Sets the part of the surface the app's map can use: [visible] is what
     * isn't covered right now, [stable] what stays uncovered as host cards
     * come and go. Rects are in surface pixels. The app keeps its vehicle
     * marker and route inside them.
     */
    fun setAreas(visible: PixelRect, stable: PixelRect) {
        if (stopped) return
        if (visible == visibleArea && stable == stableArea) return
        visibleArea = visible
        stableArea = stable
        connection?.let { sendAreas(it) }
    }

    /**
     * Passes a gesture on the map to the app through its surface callback,
     * as Android Auto does on a touch screen: scroll, fling, scale or click.
     */
    fun sendMapGesture(gesture: MapGesture) {
        if (stopped) return
        val conn = connection ?: return
        if (!conn.alive) return
        val callback = conn.surfaceCallback ?: return
        guarded("map ${gesture.javaClass.simpleName}") {
            when (gesture) {
                is MapGesture.Scroll -> callback.onScroll(gesture.distanceX, gesture.distanceY)
                is MapGesture.Fling -> callback.onFling(gesture.velocityX, gesture.velocityY)
                is MapGesture.Scale -> callback.onScale(gesture.focusX, gesture.focusY, gesture.factor)
                is MapGesture.Click -> callback.onClick(gesture.x, gesture.y)
            }
        }
    }

    /**
     * Tells the app its surface is going away, then pauses, stops and unbinds
     * it. [onStopped] runs on the main thread once the app has let go of the
     * surface, or after [SURFACE_RELEASE_TIMEOUT_MS] if it doesn't answer, so
     * the caller can then free the surface.
     */
    fun stop(onStopped: () -> Unit) {
        if (stopped) {
            onStopped()
            return
        }
        stopped = true
        main.removeCallbacks(startTimeout)
        val conn = connection
        connection = null
        var finished = false
        val finish = {
            if (!finished) {
                finished = true
                guarded("onAppPause/onAppStop") {
                    conn?.app?.onAppPause(ignoreResult())
                    conn?.app?.onAppStop(ignoreResult())
                }
                unbind()
                log("stopped")
                onStopped()
            }
        }
        val callback = conn?.surfaceCallback
        val sent = conn?.sentSize
        val sentSurface = surface
        if (callback != null && sent != null && sentSurface != null) {
            try {
                callback.onSurfaceDestroyed(
                    Bundleable.create(SurfaceContainer(sentSurface, sent.width, sent.height, sent.dpi)),
                    object : IOnDoneCallback.Stub() {
                        override fun getInterfaceVersion(): Int = IOnDoneCallback.VERSION
                        override fun onSuccess(response: Bundleable?) = post(finish)
                        override fun onFailure(failureResponse: Bundleable?) = post(finish)
                    },
                )
                main.postDelayed({ finish() }, SURFACE_RELEASE_TIMEOUT_MS)
            } catch (e: Exception) {
                log("onSurfaceDestroyed failed: $e")
                finish()
            }
        } else {
            finish()
        }
    }

    /** Names the app, and for the driver display its screen: Android then gives each session a binder of its own. */
    private fun appIntent(): Intent {
        val intent = Intent(CarApps.ACTION_CAR_APP_SERVICE).setComponent(target)
        sessionInfo?.let { SessionInfoIntentEncoder.encode(it, intent) }
        return intent
    }

    private fun bind() {
        val intent = appIntent()
        val accepted = try {
            context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            log("bindService threw $e")
            false
        }
        bound = true
        if (accepted) {
            watchStart()
        } else {
            log("bindService returned false")
            // Android keeps the connection even when it refuses to bind.
            unbind()
            listener.onStatus("Can't reach ${label()}. Is it still installed?", true)
        }
    }

    /** Gives the app [START_TIMEOUT_MS] from now to send its first template. */
    private fun watchStart() {
        main.removeCallbacks(startTimeout)
        main.postDelayed(startTimeout, START_TIMEOUT_MS)
    }

    private fun unbind() {
        main.removeCallbacks(startTimeout)
        if (bound) runCatching { context.unbindService(serviceConnection) }
        bound = false
    }

    private fun requestAppInfo(conn: Connection) {
        conn.app.getAppInfo(
            done(conn, "getAppInfo") { result ->
                val info = result as? AppInfo
                if (info == null) {
                    fail("getAppInfo returned ${result?.javaClass?.name}", "${label()} sent an unexpected reply")
                    return@done
                }
                log(
                    "app uses car-app library ${info.libraryDisplayVersion}, " +
                        "API levels ${info.minCarAppApiLevel}..${info.latestCarAppApiLevel}",
                )
                val level = min(CarAppApiLevels.getLatest(), info.latestCarAppApiLevel)
                if (level < info.minCarAppApiLevel) {
                    fail(
                        "no common API level (host ${CarAppApiLevels.getLatest()})",
                        "${label()} needs a newer car app host",
                    )
                    return@done
                }
                if (driverDisplay && level < DRIVER_DISPLAY_API_LEVEL) {
                    fail("no driver display at API level $level", "${label()} has no map for this screen")
                    return@done
                }
                handshake(conn, level)
            },
        )
    }

    private fun handshake(conn: Connection, level: Int) {
        log("handshake as ${context.packageName} at API level $level")
        conn.app.onHandshakeCompleted(
            Bundleable.create(HandshakeInfo(context.packageName, level)),
            done(conn, "onHandshakeCompleted", rejection = "${label()} doesn't accept rustauto as a host") {
                log("handshake accepted")
                create(conn)
            },
        )
    }

    private fun create(conn: Connection) {
        val geom = geometry ?: return fail("no video geometry before onAppCreate", "Internal error: no screen size")
        val intent = appIntent()
        conn.app.onAppCreate(
            carHost,
            intent,
            carConfiguration(geom),
            done(conn, "onAppCreate") {
                conn.created = true
                conn.app.onAppStart(
                    done(conn, "onAppStart") {
                        conn.app.onAppResume(
                            done(conn, "onAppResume") {
                                log("app created, started and resumed")
                                rebinds = 0
                                getAppManager(conn)
                            },
                        )
                    },
                )
            },
        )
    }

    private fun getAppManager(conn: Connection) {
        conn.app.getManager(
            "app",
            done(conn, "getManager(app)") { result ->
                val manager = result as? IAppManager
                if (manager == null) {
                    log("getManager(app) returned ${result?.javaClass?.name}")
                    return@done
                }
                conn.appManager = manager
                fetchTemplate(conn)
            },
        )
    }

    /**
     * Asks for the app's current template, as a host does after
     * `invalidate()`. Every template becomes a [CarScreen]; a
     * `NavigationTemplate` also feeds the turn cards. The template's name
     * goes in the log when the app changes screen.
     */
    private fun fetchTemplate(conn: Connection) {
        val manager = conn.appManager ?: return
        manager.getTemplate(
            done(conn, "getTemplate") { result ->
                main.removeCallbacks(startTimeout)
                val wrapper = result as? TemplateWrapper
                val template = wrapper?.template
                val name = template?.javaClass?.simpleName ?: result?.javaClass?.simpleName
                if (name != conn.lastTemplate) {
                    conn.lastTemplate = name
                    log("app template: $name")
                }
                conn.template = template
                publishScreen(conn, wrapper)
                publishNavigation(conn)
            },
        )
    }

    /** Reads the template into the screen rustauto draws, and keeps its listeners for [perform]. */
    private fun publishScreen(conn: Connection, wrapper: TemplateWrapper?) {
        val read = wrapper?.let {
            try {
                templates.read(it.template, it.id)
            } catch (e: Exception) {
                log("couldn't read the app's ${it.template.javaClass.simpleName}: $e")
                null
            }
        }
        conn.handles = read?.handles
        val line = read?.screen?.describe() ?: "none"
        if (line != lastScreenLog) {
            lastScreenLog = line
            log("screen: $line")
        }
        listener.onScreen(read?.screen)
    }

    /**
     * Does what a tap on the app's screen asks: calls the template's click,
     * toggle, selection or search listener in the app, or its back handler.
     * The app usually answers by invalidating, and the bridge fetches its
     * new template.
     */
    fun perform(tap: TemplateTap) {
        val conn = connection ?: return
        if (!conn.alive) return
        val handles = conn.handles
        // The tap's name only: search taps carry what the driver typed.
        guarded("tap ${tap.javaClass.simpleName}") {
            when (tap) {
                is TemplateTap.Click ->
                    (handles?.get(tap.handle) as? OnClickDelegate)?.sendClick(appCallback("onClick"))
                        ?: log("tap: no click listener ${tap.handle}")
                TemplateTap.Back -> {
                    val manager = conn.appManager ?: return@guarded
                    manager.onBackPressed(done(conn, "onBackPressed"))
                }
                is TemplateTap.Toggle ->
                    (handles?.get(tap.handle) as? OnCheckedChangeDelegate)
                        ?.sendCheckedChange(tap.checked, appCallback("onCheckedChange"))
                is TemplateTap.Select ->
                    (handles?.get(tap.handle) as? OnSelectedDelegate)?.sendSelected(tap.index, appCallback("onSelected"))
                is TemplateTap.SearchChanged ->
                    (handles?.get(tap.handle) as? SearchCallbackDelegate)
                        ?.sendSearchTextChanged(tap.text, appCallback("onSearchTextChanged"))
                is TemplateTap.SearchSubmitted ->
                    (handles?.get(tap.handle) as? SearchCallbackDelegate)
                        ?.sendSearchSubmitted(tap.text, appCallback("onSearchSubmitted"))
                is TemplateTap.Visible ->
                    (handles?.get(tap.handle) as? OnItemVisibilityChangedDelegate)
                        ?.sendItemVisibilityChanged(tap.start, tap.end, appCallback("onItemVisibilityChanged"))
            }
        }
    }

    /** A reply handler for a template listener; only failures are logged. */
    private fun appCallback(step: String): OnDoneCallback = object : OnDoneCallback {
        override fun onFailure(response: Bundleable) {
            post {
                val failure = runCatching { response.get() as? FailureResponse }.getOrNull()
                val trace = failure?.stackTrace?.lineSequence()?.take(4)?.joinToString("\n    ")
                log("FAIL: $step was rejected by the app:\n    ${trace ?: "no details"}")
            }
        }
    }

    private fun onTrip(bundle: Bundleable?) {
        val conn = connection ?: return
        val trip = try {
            bundle?.get() as? Trip
        } catch (e: Exception) {
            log("updateTrip data could not be read: $e")
            null
        }
        conn.trip = trip
        publishNavigation(conn)
        publishTurn(conn)
    }

    private fun publishTurn(conn: Connection) {
        if (!conn.alive || !conn.navigating) return
        val turn = try {
            conn.trip?.let { reader.turn(it) }
        } catch (e: Exception) {
            log("couldn't read the trip's next turn: $e")
            null
        }
        listener.onTurn(turn)
    }

    /** Reads the turn cards from the current template and trip, and hands them to the listener. */
    private fun publishNavigation(conn: Connection) {
        if (!conn.alive) return
        val template = conn.template as? NavigationTemplate
        val display = if (template == null) {
            null
        } else {
            try {
                reader.read(template, conn.trip.takeIf { conn.navigating })
            } catch (e: Exception) {
                log("couldn't read the navigation template: $e")
                null
            }
        }
        val line = display?.stage() ?: "none"
        if (line != lastNavigationLog) {
            lastNavigationLog = line
            log("guidance: $line")
        }
        listener.onNavigation(display)
    }

    private fun onSurfaceCallback(callback: ISurfaceCallback?) {
        val conn = connection ?: return
        conn.surfaceCallback = callback
        conn.sentSize = null
        if (callback == null) {
            log("app cleared its surface callback")
            return
        }
        log("app registered a surface callback")
        sendSurfaceIfReady(conn)
    }

    private fun sendSurfaceIfReady(conn: Connection) {
        val callback = conn.surfaceCallback ?: return
        val surface = surface ?: return
        val size = surfaceSize ?: return
        val previous = conn.sentSize
        if (previous == size) return
        conn.sentSize = size
        guarded("surface handoff") {
            if (previous != null) {
                callback.onSurfaceDestroyed(
                    Bundleable.create(SurfaceContainer(surface, previous.width, previous.height, previous.dpi)),
                    done(conn, "onSurfaceDestroyed"),
                )
            }
            log("sending a ${size.width}x${size.height} surface at ${size.dpi} dpi")
            listener.onSurfaceSent()
            callback.onSurfaceAvailable(
                Bundleable.create(SurfaceContainer(surface, size.width, size.height, size.dpi)),
                done(conn, "onSurfaceAvailable"),
            )
            conn.sentVisible = null
            conn.sentStable = null
            sendAreas(conn)
        }
    }

    /** Sends the visible and stable areas if the app has its surface and they changed. */
    private fun sendAreas(conn: Connection) {
        val callback = conn.surfaceCallback ?: return
        val size = conn.sentSize ?: return
        val visible = areaWithin(visibleArea, size)
        val stable = areaWithin(stableArea, size)
        if (visible == conn.sentVisible && stable == conn.sentStable) return
        conn.sentVisible = visible
        conn.sentStable = stable
        log("visible area ${visible.toShortString()}, stable area ${stable.toShortString()}")
        guarded("area update") {
            callback.onVisibleAreaChanged(Rect(visible), done(conn, "onVisibleAreaChanged"))
            callback.onStableAreaChanged(Rect(stable), done(conn, "onStableAreaChanged"))
        }
    }

    /** [area] clipped to a surface of [size]; the whole surface if it's unset or empty. */
    private fun areaWithin(area: PixelRect?, size: SurfaceSize): Rect {
        val whole = Rect(0, 0, size.width, size.height)
        if (area == null) return whole
        val rect = Rect(area.left, area.top, area.right, area.bottom)
        return if (rect.intersect(whole) && !rect.isEmpty) rect else whole
    }

    private fun carConfiguration(geometry: VideoGeometry): Configuration =
        Configuration(context.resources.configuration).apply {
            densityDpi = geometry.dpi
            screenWidthDp = geometry.contentWidthDp
            screenHeightDp = geometry.contentHeightDp
            smallestScreenWidthDp = min(screenWidthDp, screenHeightDp)
            night?.let { dark ->
                val mode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
            }
            orientation = if (geometry.content.width >= geometry.content.height) {
                Configuration.ORIENTATION_LANDSCAPE
            } else {
                Configuration.ORIENTATION_PORTRAIT
            }
        }

    /**
     * Runs a call into the app. Binder calls to an app whose process just
     * died throw (DeadObjectException); that must not take rustauto down.
     */
    private fun guarded(step: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            log("$step failed: $e")
        }
    }

    private fun fail(logLine: String, status: String) {
        log("FAIL: $logLine")
        // This says more than the timeout would.
        main.removeCallbacks(startTimeout)
        listener.onStatus(status, true)
    }

    /**
     * A reply handler for one call on [conn]. Replies that arrive after the
     * connection was replaced or the bridge stopped are ignored. If the app
     * rejects the call, the first lines of its stack trace are logged and,
     * when [rejection] is set, shown as a problem.
     */
    private fun done(
        conn: Connection,
        step: String,
        rejection: String? = null,
        onOk: (Any?) -> Unit = {},
    ): IOnDoneCallback = object : IOnDoneCallback.Stub() {
        override fun getInterfaceVersion(): Int = IOnDoneCallback.VERSION

        override fun onSuccess(response: Bundleable?) = post {
            if (!conn.alive) return@post
            runCatching { response?.get() }.fold(
                onSuccess = { value -> guarded(step) { onOk(value) } },
                onFailure = { fail("$step reply could not be read: $it", "${label()} sent a reply rustauto can't read") },
            )
        }

        override fun onFailure(failureResponse: Bundleable?) = post {
            if (!conn.alive) return@post
            val failure = runCatching { failureResponse?.get() as? FailureResponse }.getOrNull()
            val trace = failure?.stackTrace?.lineSequence()?.take(4)?.joinToString("\n    ")
            log("FAIL: $step was rejected by the app:\n    ${trace ?: "no details"}")
            if (rejection != null) {
                main.removeCallbacks(startTimeout)
                listener.onStatus(rejection, true)
            }
        }
    }

    private fun ignoreResult(): IOnDoneCallback = object : IOnDoneCallback.Stub() {
        override fun getInterfaceVersion(): Int = IOnDoneCallback.VERSION
        override fun onSuccess(response: Bundleable?) {}
        override fun onFailure(failureResponse: Bundleable?) {}
    }

    private fun label(): String = CarApps.label(context, target)

    private fun post(block: () -> Unit) {
        main.post(block)
    }

    private fun log(line: String) {
        Log.i(TAG, if (driverDisplay) "driver display: $line" else line)
    }

    companion object {
        const val TAG = "rustauto-carhost"

        /** How long [stop] waits for the app to let go of its surface. */
        const val SURFACE_RELEASE_TIMEOUT_MS = 500L

        /** How long the app gets from binding to its first template. Starting cold takes a few seconds. */
        const val START_TIMEOUT_MS = 20_000L

        /** `CarToast.LENGTH_LONG`. */
        private const val TOAST_LONG = 1

        /** The first Car App API level with sessions for the instrument cluster. */
        private const val DRIVER_DISPLAY_API_LEVEL = 6

        private const val MAX_REBINDS = 3
        private const val REBIND_DELAY_MS = 1_000L
    }
}
