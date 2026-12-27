package ca.gureet.rustauto.projection

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateFormat
import android.util.Log
import android.view.KeyEvent
import ca.gureet.rustauto.carhost.CarAppBridge
import ca.gureet.rustauto.carhost.CarTurn
import ca.gureet.rustauto.carhost.CarProfiles
import ca.gureet.rustauto.carhost.HostSettings
import ca.gureet.rustauto.carhost.VideoSourceChoice
import ca.gureet.rustauto.carhost.VoiceAssistant
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.MapFrame
import ca.gureet.rustauto.compositor.MapSource
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.compositor.SurfaceLayer
import ca.gureet.rustauto.compositor.VideoGeometry
import ca.gureet.rustauto.dashboard.ClearArea
import ca.gureet.rustauto.dashboard.Control
import ca.gureet.rustauto.dashboard.DashboardFrame
import ca.gureet.rustauto.dashboard.DashboardLayout
import ca.gureet.rustauto.dashboard.DashboardMode
import ca.gureet.rustauto.dashboard.DashboardPainter
import ca.gureet.rustauto.dashboard.PhoneStatus
import ca.gureet.rustauto.dashboard.RailIcons
import ca.gureet.rustauto.dashboard.TouchMapping
import ca.gureet.rustauto.dashboard.TouchMarker
import ca.gureet.rustauto.dashboard.TouchMode
import ca.gureet.rustauto.launcher.AppLauncher
import ca.gureet.rustauto.launcher.InstalledApps
import ca.gureet.rustauto.launcher.LauncherEntry
import ca.gureet.rustauto.launcher.LauncherPainter
import ca.gureet.rustauto.media.MediaAccess
import ca.gureet.rustauto.media.MediaWatcher
import ca.gureet.rustauto.media.NowPlaying
import ca.gureet.rustauto.mediascreen.MediaPainter
import ca.gureet.rustauto.mediascreen.MediaScreen
import ca.gureet.rustauto.messages.MessagePainter
import ca.gureet.rustauto.messages.MessageScreen
import ca.gureet.rustauto.overlay.NavDisplay
import ca.gureet.rustauto.overlay.OverlayParts
import ca.gureet.rustauto.phone.CallCenter
import ca.gureet.rustauto.phone.PhonePainter
import ca.gureet.rustauto.phone.PhoneScreen
import ca.gureet.rustauto.template.ButtonRules
import ca.gureet.rustauto.template.CarScreen
import ca.gureet.rustauto.template.Finger
import ca.gureet.rustauto.template.MapGesture
import ca.gureet.rustauto.template.MapGestures
import ca.gureet.rustauto.template.TemplateController
import ca.gureet.rustauto.template.TemplatePainter
import ca.gureet.rustauto.theme.AppDetails
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.CardMotion
import ca.gureet.rustauto.theme.Motion
import kotlin.math.roundToInt

/**
 * What one session shows on the car screen: which layers go into the
 * encoder's [LayerStack] and who draws them.
 *
 * Main thread only, except [release].
 */
interface Scene {
    /** Video (re)started with [geometry]. Called on every start; usually the same geometry. */
    fun onVideoStarted(geometry: VideoGeometry, fps: Int)

    /** A setting changed: what of it applies at once takes effect. */
    fun onSettingsChanged() {}

    /** The car turned out to be another one than last time, with [choice] as its map. */
    fun onCarChanged(choice: VideoSourceChoice) {}

    /** The head unit's touch screen is [width] x [height]; touches come in those coordinates. */
    fun onTouchScreen(width: Int, height: Int) {}

    /**
     * A touch on the car screen: [action] as sent by the head unit (0 press,
     * 1 release, 2 drag, 5 and 6 a second finger down and up), [pointers]
     * packed as id, x, y for each finger, [timeMs] when it arrived
     * (`SystemClock.uptimeMillis()`).
     */
    fun onTouch(action: Int, actionIndex: Int, pointers: IntArray, timeMs: Long) {}

    /**
     * The driver display shows a copy of the map, [width] x [height] pixels:
     * from now on the app's map has to be at least that big.
     */
    fun onMapCopy(width: Int, height: Int) {}

    /** The car reported day ([night] false) or night, from its light sensor or headlights. */
    fun onCarNight(night: Boolean) {}

    /** A steering wheel key went down or up ([ca.gureet.rustauto.RustAutoCallback.onKey]). */
    fun onKey(code: Int, down: Boolean, longPress: Boolean) {}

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
            onRestartPicture: () -> Unit,
            /** The map app started or stopped navigating a route. */
            onNavigating: (Boolean) -> Unit,
            /** The next turn of its route changed, or there's none. A route that stops ends it too. */
            onTurn: (CarTurn?) -> Unit,
            /** Which map app runs, its theme or its turn data changed. */
            onMapApp: (MapApp) -> Unit = {},
        ): Scene = when (choice) {
            VideoSourceChoice.TestPattern -> TestPatternScene(layers)
            VideoSourceChoice.NoMapApp ->
                SwitchingScene(context, null, layers, onCarAppStatus, onExitToCar, onRestartPicture, onNavigating, onTurn, onMapApp)
            is VideoSourceChoice.CarApp ->
                SwitchingScene(context, choice, layers, onCarAppStatus, onExitToCar, onRestartPicture, onNavigating, onTurn, onMapApp)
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
 * draws its first frame, and again if it stops. With no navigation app
 * installed the card stays, saying so, and everything else works.
 *
 * The app's surface always covers the whole visible area, so switching
 * between split and full screen never resizes it. Instead the app is told
 * which part of its surface nothing covers (its visible and stable areas),
 * and keeps the vehicle and route there.
 *
 * The app's own screen (its template: buttons over the map, a place list,
 * search, settings) is drawn by a [TemplateController] in a layer between
 * the map and the dashboard, inside the dashboard's map area.
 *
 * The rail's music button opens a media app full screen ([MediaScreen],
 * Milestone 7) in an opaque layer over everything but the rail; the music
 * button again, the navigation button or the split/full toggle closes it.
 *
 * The rail's apps button opens the app launcher ([AppLauncher]) in the same
 * place: the car apps, the phone, the messaging apps, the media apps and the
 * car's own screen. A media app, the phone or a messaging app's
 * conversations (in the message panel) open out of the tile. The phone screen
 * ([PhoneScreen]) also opens from the rail's clock, and by itself when a
 * call rings; while a call is on with the phone screen closed, the clock
 * becomes a green call chip that opens it again.
 *
 * Messages (Milestone 6, [MessageScreen]) go in a layer above everything but
 * the rail: a banner for each new message in the music player's place (the
 * player shrinks beside it), and a conversation panel beside the map from
 * the banner or the rail's messages button. The panel's part of the map is
 * left out of the app's visible area while it's open; the banner's isn't,
 * so the map doesn't shift for a few seconds' banner.
 *
 * With the full screen apps setting on, those screens and the message panel
 * cover the whole map instead, and the rail docks to the screen's edge while
 * one is open. The app underneath isn't told: its map keeps running, and a
 * copy of it on the driver display doesn't move.
 *
 * A touch belongs to whatever the finger lands on first: rustauto's rail,
 * then a message banner or panel, then the media screen while it's open;
 * otherwise rustauto's player and cards, then the app's screen, then the
 * map: drags, flings, pinches and taps there go to the app through
 * [MapGestures], as Android Auto sends them.
 */
class CarAppScene(
    private val context: Context,
    /** The car app drawing the map; null when no navigation app is installed. */
    private val app: VideoSourceChoice.CarApp?,
    private val layers: LayerStack,
    private val onCarAppStatus: (String) -> Unit,
    private val onExitToCar: () -> Unit,
    /** The rail's Restart picture button: stop the video and start it again. */
    private val onRestartPicture: () -> Unit,
    private val onNavigating: (Boolean) -> Unit = {},
    private val onTurn: (CarTurn?) -> Unit = {},
    private val onMapApp: (MapApp) -> Unit = {},
    /** The app launcher picked another car app: the session should show it instead ([SwitchingScene]). */
    private val onSwitchApp: (VideoSourceChoice.CarApp) -> Unit = {},
) : Scene {
    private val main = Handler(Looper.getMainLooper())
    private val apps = AppDetails(context)
    /** Apps other than the map fill the screen instead of floating over it. */
    private val fullScreenApps = HostSettings.fullScreenApps(context)
    private val statusPainter = StatusCardPainter()
    private val dashboardPainter = DashboardPainter()
    private val templatePainter = TemplatePainter()
    private val templates = TemplateController(
        painter = templatePainter,
        perform = { tap -> bridge?.perform(tap) },
        onScreenChanged = { relayout() },
        appName = app?.label,
        rules = ButtonRules.of(app?.component?.packageName),
    )
    private val installedApps = InstalledApps(context) { onAppsChanged() }
    private val mediaPainter = MediaPainter(fullScreenApps)
    private val mediaScreen = MediaScreen(context, mediaPainter, installedApps)
    private val launcherPainter = LauncherPainter(fullScreenApps)
    private val launcher = AppLauncher(context, launcherPainter, installedApps, apps) { entry, icon -> main.post { if (!stopped) launch(entry, icon) } }
    private val phonePainter = PhonePainter(fullScreenApps)
    private val phoneScreen = PhoneScreen(
        context,
        phonePainter,
        onOpenChanged = { open -> if (!stopped) onCallOpenedPhone(open) },
        onCallChanged = { if (!stopped) render() },
    )

    /** The phone screen opened by itself for a call over the media screen, which comes back when the call ends. */
    private var resumeMediaAfterCall = false
    private val bannerPainter = MessagePainter(MessagePainter.Part.BANNER)
    private val panelPainter = MessagePainter(MessagePainter.Part.PANEL, fullScreenApps)
    private val messages = MessageScreen(
        context,
        apps,
        paint = { frame ->
            bannerPainter.show(frame)
            panelPainter.show(frame)
        },
        onChanged = { relayoutNeeded -> if (!stopped) if (relayoutNeeded) relayout() else render() },
        onOpening = { onMessagesOpening() },
        fullScreen = fullScreenApps,
    )
    /** The message panel's area as the app was last told it's covered, and the one it will be told next. */
    private var mapPanel: PixelRect? = null
    private var pendingPanel: PixelRect? = null
    private val settlePanel = Runnable {
        if (!stopped) {
            mapPanel = pendingPanel
            relayout()
        }
    }
    private val statusReader = PhoneStatusReader(context)
    private var phoneStatus: PhoneStatus? = null
    private val touch = TouchMapping()
    /** Debugging: a marker where each touch lands, when the setting is on. */
    private val touchMarker = if (HostSettings.showTouches(context)) TouchMarker() else null
    private var owner: TouchOwner = TouchOwner.None
    private val mapGestures = MapGestures()
    private val confirmMapTap = Runnable {
        if (!stopped) mapGestures.confirmTap(SystemClock.uptimeMillis())?.let { sendToMap(listOf(it)) }
    }
    private val playerPosition = HostSettings.playerPosition(context)
    private var mode = HostSettings.dashboardMode(context)
    /** Day or night as the car last reported it; null until it does (or if it never will). */
    private var carNight: Boolean? = null
    private val themeChoice = HostSettings.themeChoice(context)
    private val turnCardOpacity = HostSettings.turnCardOpacity(context) / 100f
    private val playerOpacity = HostSettings.playerOpacity(context) / 100f
    /** The rail's voice button: opt-in, and only with an assistant installed. */
    private val voiceButton = HostSettings.voiceButton(context) && VoiceAssistant.available(context)
    /** Debugging: the rail's Restart picture button, when the setting is on. */
    private val restartButton = HostSettings.restartButton(context)
    private var theme = CarTheme.of(isNight())

    init {
        Motion.reduced = !ValueAnimator.areAnimatorsEnabled()
    }
    private var appLayer: SurfaceLayer? = null

    /** The part of the app's map that nothing covers, as the app was last told. */
    private var mapClear: PixelRect? = null

    /** How big a copy of the map the driver display shows; 0 for none. Stays for the session once set. */
    private var copyWidth = 0
    private var copyHeight = 0

    /** The app's surface, and the part of it on the main screen. */
    private var mapFrame: MapFrame? = null

    private val statusLayer = SceneLayer(statusPainter, LayerStack.Z_STATUS)
    private val templateLayer = SceneLayer(templatePainter, LayerStack.Z_TEMPLATE)
    private val launcherLayer = SceneLayer(launcherPainter, LayerStack.Z_MEDIA, visible = false)
    private val mediaLayer = SceneLayer(mediaPainter, LayerStack.Z_MEDIA, visible = false)
    private val phoneLayer = SceneLayer(phonePainter, LayerStack.Z_MEDIA, visible = false)
    private val dashboardLayer = SceneLayer(dashboardPainter, LayerStack.Z_DASHBOARD)
    // Their painters show them while there's something to show (and while it goes out).
    private val panelLayer = SceneLayer(panelPainter, if (fullScreenApps) LayerStack.Z_MEDIA else LayerStack.Z_MESSAGES, visible = false)
    private val bannerLayer = SceneLayer(bannerPainter, LayerStack.Z_MESSAGES, visible = false)

    /**
     * What rustauto draws over the app's surface, in the order the layers are
     * added. The launcher comes before the media and phone screens, so that
     * they grow out of its tiles over it as it fades.
     */
    private val canvasLayers = listOfNotNull(
        statusLayer,
        templateLayer,
        launcherLayer,
        mediaLayer,
        phoneLayer,
        dashboardLayer,
        panelLayer,
        bannerLayer,
        touchMarker?.let { SceneLayer(it, LayerStack.Z_DEBUG) },
    )

    /** The screens that open over everything but the rail; one is open at a time. */
    private val cards: List<SceneCard> = listOf(phoneScreen, mediaScreen, launcher)
    private val openCard: SceneCard? get() = cards.firstOrNull { it.isOpen }

    /** An app fills the screen, and the rail is docked. */
    private val docked: Boolean get() = fullScreenApps && (openCard != null || messages.isOpen)

    /** How the full-screen apps come and go ([comeForward]). */
    private val cardMotions = listOfNotNull(
        mediaPainter.cardMotion,
        phonePainter.cardMotion,
        launcherPainter.cardMotion,
        panelPainter.cardMotion,
    )

    /** Every screen, in the order they're drawn and stopped. */
    private val screens: List<SceneScreen> = listOf(templates, mediaScreen, launcher, phoneScreen, messages)
    private var navigation: NavDisplay? = null
    private var nowPlaying: NowPlaying? = null
    private var media: MediaWatcher? = null
    private val wheelKeys = WheelKeys()
    private var mediaAccess = false
    private var layout: DashboardLayout? = null
    private var bridge: CarAppBridge? = null
    private var geometry: VideoGeometry? = null
    /** As the head unit gave it, before the picture settings ([PictureSettings.applyTo]). */
    private var carGeometry: VideoGeometry? = null
    private var carFps = 0
    /** The picture settings leave part of what the car shows black. */
    private var inset = false
    private var statusShowing = true
    private var ticks = 0
    private var stopped = false
    private val portraitPlayer = HostSettings.portraitPlayerSize(context)

    private val bridgeListener = object : CarAppBridge.Listener {
        override fun onStatus(message: String, problem: Boolean) {
            if (stopped) return
            statusPainter.show(app?.label.orEmpty(), message, problem)
            statusLayer.visible = true
            statusShowing = true
            shareMap()
            render()
            onCarAppStatus("${app?.label}: $message")
        }

        override fun onSurfaceSent() {
            if (stopped) return
            // Hide the status card as soon as the app draws into the new surface.
            appLayer?.notifyNextFrame {
                main.post {
                    if (!stopped) {
                        statusLayer.visible = false
                        statusShowing = false
                        shareMap()
                        render()
                        onCarAppStatus("${app?.label}: running")
                    }
                }
            }
        }

        override fun onNavigation(display: NavDisplay?) {
            if (stopped || display == navigation) return
            val partsChanged = display?.parts != navigation?.parts
            navigation = display
            shareApp()
            if (partsChanged) relayout() else render()
        }

        override fun onNavigating(active: Boolean) {
            if (!stopped) this@CarAppScene.onNavigating(active)
        }

        override fun onTurn(turn: CarTurn?) {
            if (!stopped) this@CarAppScene.onTurn(turn)
        }

        override fun onScreen(screen: CarScreen?) {
            if (stopped) return
            templates.show(screen)
        }

        override fun onToast(text: String, long: Boolean) {
            if (stopped) return
            templates.toast(text, long)
        }
    }

    /** Redraws the clock and the track's progress once a second, on the second. */
    private val ticker = object : Runnable {
        override fun run() {
            if (stopped) return
            ticks++
            // Notification access may be granted while connected; pick it up within a few seconds.
            if (!mediaAccess && ticks % ACCESS_CHECK_TICKS == 0 && MediaAccess.granted(context)) startMedia()
            // The phone's dark theme can change while connected (Automatic follows it without a car signal).
            updateTheme()
            // So can its animation setting: off makes every transition a short fade.
            Motion.reduced = !ValueAnimator.areAnimatorsEnabled()
            mediaScreen.tick()
            phoneScreen.tick()
            if (ticks % STATUS_TICKS == 1) phoneStatus = statusReader.read()
            render()
            val now = System.currentTimeMillis()
            main.postDelayed(this, (TICK_MS - now % TICK_MS).coerceAtLeast(MIN_TICK_MS))
        }
    }

    override fun onSettingsChanged() {
        val car = carGeometry ?: return
        if (HostSettings.picture(context).applyTo(car) != geometry) onVideoStarted(car, carFps)
    }

    override fun onVideoStarted(geometry: VideoGeometry, fps: Int) {
        if (stopped) return
        carGeometry = geometry
        carFps = fps
        show(geometry, HostSettings.picture(context).applyTo(geometry))
    }

    /** Lays the screen out in [geometry], the part of the car's picture ([car]) that's in use. */
    private fun show(car: VideoGeometry, geometry: VideoGeometry) {
        val content = geometry.content
        val shown = car.content
        val previous = this.geometry
        this.geometry = geometry
        touch.setVideoFrame(car.width, car.height, shown.left, shown.top, shown.width, shown.height)
        inset = content != shown
        touch.setPicture(content.left - shown.left, content.top - shown.top, inset)
        val surfaceLayer = appLayer
        val frame = MapFrame.of(content.width, content.height, copyWidth, copyHeight)
        mapFrame = frame
        if (surfaceLayer == null) {
            val created = SurfaceLayer(frame.width, frame.height, content, statsLabel = "map app")
            created.frame = frame
            appLayer = created
            layers.add(created, LayerStack.Z_BASE)
            canvasLayers.forEach { it.addTo(layers, content) }
            val newBridge = app?.let { CarAppBridge(context, it.component, bridgeListener) }
            bridge = newBridge
            if (newBridge == null) statusPainter.show(NO_MAP_APP_TITLE, NO_MAP_APP_HINT)
            startMedia()
            messages.start()
            phoneScreen.start()
            installedApps.start()
            relayout()
            Log.i(
                TAG,
                "dashboard: ${mode.name.lowercase()}, mini player ${playerPosition.name.lowercase()}, " +
                    "ui scale ${"%.2f".format(layout?.uiScale ?: 1f)}",
            )
            logTouchMapping(geometry)
            main.post(ticker)
            // The app needs the screen size and day or night in onAppCreate, so set them first.
            newBridge?.setNight(theme.night)
            newBridge?.setSurface(created.surface, geometry, frame)
            newBridge?.start()
            shareApp()
        } else if (geometry != previous) {
            canvasLayers.forEach { it.resize(content) }
            resizeMap(surfaceLayer, geometry, frame)
        }
    }

    override fun onMapCopy(width: Int, height: Int) {
        if (stopped || (width == copyWidth && height == copyHeight)) return
        copyWidth = width
        copyHeight = height
        val geom = geometry ?: return
        val layer = appLayer ?: return
        val frame = MapFrame.of(geom.content.width, geom.content.height, width, height)
        if (frame == mapFrame) return
        mapFrame = frame
        Log.i(TAG, "map: ${frame.width}x${frame.height} so that the driver display's copy is sharp")
        resizeMap(layer, geom, frame)
    }

    /** Tells the driver display about the app; it stops with this scene. */
    private fun shareApp() {
        onMapApp(if (stopped || bridge == null) MapApp() else MapApp(app?.component, theme.night, navigation))
    }

    private fun resizeMap(layer: SurfaceLayer, geometry: VideoGeometry, frame: MapFrame) {
        layer.resize(frame.width, frame.height, geometry.content)
        layer.frame = frame
        relayout()
        bridge?.setSurface(layer.surface, geometry, frame)
    }

    /**
     * The steering wheel's media and call keys ([WheelKeys]), bound when the
     * setting is on: the music app playing, and the phone's call or the
     * phone screen.
     */
    override fun onKey(code: Int, down: Boolean, longPress: Boolean) {
        if (stopped) return
        val action = wheelKeys.onKey(code, down, CallCenter.current?.state) ?: return
        Log.i(TAG, "wheel key ${KeyEvent.keyCodeToString(code)}${if (longPress) " (long press)" else ""}: ${action.name.lowercase()}")
        when (action) {
            WheelAction.PLAY_PAUSE -> media?.playPause()
            WheelAction.PLAY -> media?.play()
            WheelAction.PAUSE -> media?.pause()
            WheelAction.NEXT -> media?.next()
            WheelAction.PREVIOUS -> media?.previous()
            WheelAction.ANSWER -> CallCenter.answer(context)
            WheelAction.HANG_UP -> CallCenter.hangUp(context)
            // During a call it shows the call; otherwise it opens and closes the phone screen.
            WheelAction.PHONE -> if (phoneScreen.inCall) openPhoneScreen() else togglePhoneScreen()
        }
    }

    override fun onCarNight(night: Boolean) {
        if (stopped || carNight == night) return
        carNight = night
        Log.i(TAG, "car reports ${if (night) "night" else "day"}")
        updateTheme()
    }

    /** Day or night from the setting, the car and the phone's own theme. */
    private fun isNight(): Boolean {
        val phoneNight = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        return CarTheme.isNight(themeChoice, carNight, phoneNight)
    }

    /** Switches between the day and night themes when the answer changes, and tells the app. */
    private fun updateTheme() {
        val night = isNight()
        if (night == theme.night) return
        theme = CarTheme.of(night)
        Log.i(TAG, "car screen theme: ${if (night) "night" else "day"}")
        bridge?.setNight(night)
        shareApp()
        render()
    }

    override fun onTouchScreen(width: Int, height: Int) {
        touch.touchWidth = width
        touch.touchHeight = height
        geometry?.let { logTouchMapping(it) }
    }

    override fun onTouch(action: Int, actionIndex: Int, pointers: IntArray, timeMs: Long) {
        if (stopped) return
        val current = layout?.let { if (docked) it.docked() else it } ?: return
        val rawX = pointers.getOrNull(1) ?: return
        val rawY = pointers.getOrNull(2) ?: return
        if (action == TouchMapping.ACTION_PRESS) {
            // The debug setting applies from the next finger, without reconnecting.
            val mode = HostSettings.touchMode(context)
            if (mode != touch.mode) {
                touch.mode = mode
                geometry?.let { logTouchMapping(it) }
            }
        }
        touchMarker?.let { marker ->
            val lifted = action == TouchMapping.ACTION_RELEASE
            val mark = TouchMarker.Mark(
                x = touch.mapX(rawX, current.width),
                y = touch.mapY(rawY, current.height),
                rawX = rawX,
                rawY = rawY,
                how = touchReading(),
                down = !lifted,
                unit = current.px(1f),
                liftedAt = if (lifted) SystemClock.uptimeMillis() else 0L,
            )
            if (action == TouchMapping.ACTION_PRESS) {
                Log.i(TAG, "touch: car ${mark.rawX},${mark.rawY} -> ${mark.x},${mark.y} (${mark.how})")
            }
            marker.show(mark)
        }
        val x = touch.mapX(rawX, current.width)
        val y = touch.mapY(rawY, current.height)
        if (action == TouchMapping.ACTION_PRESS) {
            // A finger on the black edges the picture settings leave does nothing.
            val outside = inset && (x !in 0 until current.width || y !in 0 until current.height)
            owner = if (outside) TouchOwner.None else ownerOf(current, x, y, timeMs)
        }
        if (action == ACTION_POINTER_DOWN && owner != TouchOwner.Map) {
            // Two fingers aren't a tap on a button.
            touch.cancel()
            templates.cancel()
            (owner as? TouchOwner.Screen)?.screen?.cancel()
            owner = TouchOwner.None
            render()
            return
        }
        when (val now = owner) {
            TouchOwner.Dashboard -> {
                val before = touch.pressed
                val tapped = touch.onTouch(action, rawX, rawY, current.width, current.height) { px, py ->
                    current.hitTest(px, py, withPlayer = nowPlaying != null, railOnly = openCard != null)
                }
                if (touch.pressed != before) render()
                tapped?.let { perform(it) }
            }
            // Lifting anywhere else does nothing, as with the rail's buttons.
            TouchOwner.Clock -> if (action == TouchMapping.ACTION_RELEASE && current.clock.contains(x, y)) togglePhoneScreen()
            TouchOwner.Map -> onMapTouch(action, actionIndex, fingers(pointers, current), timeMs)
            // The press itself went to the screen's own press.
            is TouchOwner.Screen -> now.screen.onTouch(action, x, y, timeMs)
            TouchOwner.None -> Unit
        }
        if (action == TouchMapping.ACTION_RELEASE) owner = TouchOwner.None
    }

    /** Who a finger landing at ([x], [y]) belongs to: the first of these, front to back, that takes it. */
    private fun ownerOf(current: DashboardLayout, x: Int, y: Int, timeMs: Long): TouchOwner {
        val onRail = current.hitTest(x, y, withPlayer = false, railOnly = true) != null || current.rail.contains(x, y)
        val card = openCard
        return when {
            // The clock and the phone's status above the rail's buttons open the phone screen.
            current.clock.contains(x, y) -> TouchOwner.Clock
            onRail -> TouchOwner.Dashboard
            messages.press(x, y, timeMs) -> TouchOwner.Screen(messages)
            // An open card covers the rest, even where it doesn't take the finger.
            card != null -> if (card.press(x, y, timeMs)) TouchOwner.Screen(card) else TouchOwner.None
            dashboardOwns(current, x, y) -> TouchOwner.Dashboard
            templates.press(x, y, timeMs) -> TouchOwner.Screen(templates)
            else -> TouchOwner.Map
        }
    }

    /** Something opens over the map and the app's screen: it cuts off the fingers on them. */
    private fun cutOffMap() {
        templates.cancel()
        mapGestures.cancel()
        main.removeCallbacks(confirmMapTap)
    }

    /** A finger that landed on the map: its gestures go to the app, as on Android Auto. */
    private fun onMapTouch(action: Int, actionIndex: Int, fingers: List<Finger>, timeMs: Long) {
        sendToMap(mapGestures.onTouch(action, actionIndex, fingers, timeMs))
        if (action != TouchMapping.ACTION_RELEASE) return
        mapGestures.lastSummary?.let { Log.i(TAG, "map: $it") }
        if (mapGestures.tapPending) {
            // A tap is a click unless a second one follows.
            main.removeCallbacks(confirmMapTap)
            main.postDelayed(confirmMapTap, MapGestures.DOUBLE_TAP_TIMEOUT_MS)
        }
    }

    private fun sendToMap(gestures: List<MapGesture>) {
        for (gesture in gestures) {
            when (gesture) {
                is MapGesture.Click -> Log.i(TAG, "map: tap at ${gesture.x.roundToInt()},${gesture.y.roundToInt()}")
                is MapGesture.Scale -> if (gesture.factor == MapGestures.DOUBLE_TAP_FACTOR) Log.i(TAG, "map: double tap")
                else -> Unit
            }
            // Fingers are in the visible area's pixels; the app's surface may start further out.
            val shown = mapFrame?.shown
            bridge?.sendMapGesture(if (shown == null) gesture else gesture.movedBy(shown.left, shown.top))
        }
    }

    /** Every finger in [pointers] (id, x, y each), in visible-area pixels. */
    private fun fingers(pointers: IntArray, current: DashboardLayout): List<Finger> =
        (0 until pointers.size / 3).map { i ->
            Finger(
                id = pointers[i * 3],
                x = touch.mapX(pointers[i * 3 + 1], current.width).toFloat(),
                y = touch.mapY(pointers[i * 3 + 2], current.height).toFloat(),
            )
        }

    /**
     * Whether a finger landing at ([x], [y]) is rustauto's: a rail or player
     * button, anywhere outside the map, or one of rustauto's cards over it.
     */
    private fun dashboardOwns(current: DashboardLayout, x: Int, y: Int): Boolean {
        if (current.hitTest(x, y, withPlayer = nowPlaying != null) != null) return true
        if (!current.map.contains(x, y)) return true
        return dashboardCards(current).any { it.contains(x, y) }
    }

    /** rustauto's own cards over the map: the navigation card and the mini player. */
    private fun dashboardCards(current: DashboardLayout): List<PixelRect> =
        listOfNotNull(current.nav.bounds, current.player?.takeIf { it.mini && nowPlaying != null }?.frame)

    private fun perform(control: Control) {
        Log.i(TAG, "car screen tap: ${control.name.lowercase()}")
        when (control) {
            Control.MAPS -> {
                closeLauncher()
                closeMediaScreen()
                closePhoneScreen()
                messages.close()
                setMode(DashboardMode.FULL)
            }
            Control.MUSIC -> if (mediaScreen.isOpen) closeMediaScreen() else openMediaScreen()
            Control.MESSAGES -> {
                closeLauncher()
                messages.toggleInbox()
            }
            Control.APPS -> if (launcher.isOpen) closeLauncher() else openLauncher()
            Control.OPEN_PLAYER -> openMediaScreen()
            Control.END_NAVIGATION -> templates.endNavigation()
            Control.TOGGLE -> if (openCard != null || docked) {
                closeLauncher()
                // Its icon is split screen while the music screen fills the car screen.
                closeMediaScreen()
                closePhoneScreen()
                if (fullScreenApps) messages.close()
                setMode(DashboardMode.SPLIT)
            } else {
                setMode(if (mode == DashboardMode.FULL) DashboardMode.SPLIT else DashboardMode.FULL)
            }
            Control.PREVIOUS -> media?.previous()
            Control.PLAY_PAUSE -> media?.playPause()
            Control.NEXT -> media?.next()
            Control.VOICE -> VoiceAssistant.launch(context)
            Control.RESTART_PICTURE -> onRestartPicture()
            Control.EXIT -> onExitToCar()
        }
    }

    /** Shows a media app full screen: the one playing, else the last one, else the app switcher. */
    private fun openMediaScreen(pkg: String? = nowPlaying?.packageName) {
        if (mediaScreen.isOpen) return closeLauncher()
        comeForward(mediaLayer, mediaPainter.cardMotion)
        closeLauncher()
        // Fingers on the map, the app's screen or the player are cut off by the media screen.
        cutOffMap()
        messages.close()
        closePhoneScreen()
        mediaScreen.open(playingPackage = pkg)
        mediaLayer.visible = true
        // A banner moves over the media screen.
        relayout()
    }

    private fun closeMediaScreen() {
        if (!mediaScreen.isOpen) return
        mediaScreen.close()
        mediaLayer.visible = false
        relayout()
    }

    /**
     * Shows the app launcher over everything but the rail, as the media
     * screen goes, growing out of the rail's apps button.
     */
    private fun openLauncher() {
        if (launcher.isOpen) return
        cutOffMap()
        comeForward(launcherLayer, launcherPainter.cardMotion)
        messages.close()
        closeMediaScreen()
        closePhoneScreen()
        launcher.theme = theme
        launcher.inCall = phoneScreen.inCall
        launcher.unread = messages.unreadByApp
        val button = layout?.railButtons?.firstOrNull { it.control == Control.APPS }?.rect
        launcher.open(app?.component, nowPlaying?.packageName ?: HostSettings.mediaApp(context), from = button)
        launcherLayer.visible = true
        relayout()
    }

    /** Puts the launcher away; [forApp] when it's because an app opened from it (it grows as it goes instead of shrinking). */
    private fun closeLauncher(forApp: Boolean = false) {
        if (!launcher.isOpen) return
        launcher.close(forApp)
        launcherLayer.visible = false
        relayout()
    }

    /** Opens what the launcher's tile stands for; the screen or panel it opens grows out of the tile's [icon]. */
    private fun launch(entry: LauncherEntry, icon: PixelRect?) {
        when (entry) {
            is LauncherEntry.CarApp -> {
                closeLauncher()
                if (entry.component == app?.component) return
                val choice = VideoSourceChoice.CarApp(entry.component, entry.label)
                // Kept for the next connection too, as if picked in the phone's settings.
                HostSettings.save(context, choice, CarProfiles.active(context))
                onSwitchApp(choice)
            }
            is LauncherEntry.MediaApp -> {
                HostSettings.saveMediaApp(context, entry.packageName, CarProfiles.active(context))
                closeLauncher(forApp = true)
                mediaPainter.cardMotion.openFrom(icon)
                openMediaScreen(entry.packageName)
            }
            is LauncherEntry.Phone -> {
                closeLauncher(forApp = true)
                openPhoneScreen(from = icon)
            }
            is LauncherEntry.MessagingApp -> {
                closeLauncher(forApp = true)
                panelPainter.openFrom(icon)
                messages.openApp(entry.packageName, entry.label)
            }
            is LauncherEntry.CarScreen -> {
                closeLauncher()
                onExitToCar()
            }
        }
    }

    /** The clock's tap (or the call chip in its place): the phone screen, or back from it. */
    private fun togglePhoneScreen() {
        if (phoneScreen.isOpen) closePhoneScreen() else openPhoneScreen()
    }

    /** Shows the phone screen (recents, contacts, keypad, the call), growing out of [from] if it's a launcher tile. */
    private fun openPhoneScreen(from: PixelRect? = null) {
        if (phoneScreen.isOpen) return
        resumeMediaAfterCall = false
        phoneScreen.open(from)
        showPhoneLayer(true)
    }

    private fun closePhoneScreen() {
        if (!phoneScreen.isOpen) return
        resumeMediaAfterCall = false
        phoneScreen.close()
        showPhoneLayer(false)
    }

    /**
     * The phone screen opened by itself for a call, or closed by itself when
     * that call ended: the media screen it covered, if any, comes back.
     */
    private fun onCallOpenedPhone(open: Boolean) {
        if (open) {
            val resume = mediaScreen.isOpen
            showPhoneLayer(true)
            resumeMediaAfterCall = resume
        } else {
            val resume = resumeMediaAfterCall
            resumeMediaAfterCall = false
            showPhoneLayer(false)
            if (resume) openMediaScreen()
        }
    }

    /** Shows or hides the phone screen's layer. Like the media screen, it cuts off fingers on the map and covers what's under it. */
    private fun showPhoneLayer(open: Boolean) {
        if (open) {
            cutOffMap()
            comeForward(phoneLayer, phonePainter.cardMotion)
            messages.close()
            closeMediaScreen()
            closeLauncher()
        }
        phoneLayer.visible = open
        relayout()
    }

    /** The message panel cuts off fingers on the map and the app's screen, and replaces the open card. */
    private fun onMessagesOpening() {
        cutOffMap()
        comeForward(panelLayer, panelPainter.cardMotion)
        closeMediaScreen()
        closeLauncher()
        closePhoneScreen()
    }

    /** Full screen apps: [layer]'s app is about to open. It grows over the one open now, which stays until it's covered. */
    private fun comeForward(layer: SceneLayer, motion: CardMotion?) {
        if (!fullScreenApps) return
        layer.raise(layers)
        cardMotions.forEach { if (it !== motion) it.leaveForApp() }
    }

    private fun setMode(next: DashboardMode) {
        if (next == mode) return
        mode = next
        HostSettings.saveDashboardMode(context, next, CarProfiles.active(context))
        relayout()
    }

    private fun startMedia() {
        val watcher = media ?: MediaWatcher(context, apps) { playing -> onNowPlaying(playing) }.also { media = it }
        mediaAccess = watcher.start()
    }

    private fun onAppsChanged() {
        if (stopped) return
        launcher.onAppsChanged()
        mediaScreen.onAppsChanged()
    }

    private fun onNowPlaying(playing: NowPlaying?) {
        if (stopped) return
        val hadMedia = nowPlaying != null
        nowPlaying = playing
        if (hadMedia != (playing != null)) relayout() else render()
    }

    /**
     * Lays out the dashboard for the current screen, mode and contents (with
     * the player sharing its place with a message banner), and tells the app
     * which part of its map nothing covers.
     */
    private fun relayout() {
        val geom = geometry ?: return
        val content = geom.content
        val base = DashboardLayout.compute(
            width = content.width,
            height = content.height,
            dpi = geom.dpi,
            portraitPlayer = portraitPlayer,
            voiceButton = voiceButton,
            restartButton = restartButton,
            mode = mode,
            player = playerPosition,
            parts = navigation?.parts?.copy(end = templates.endAction != null) ?: OverlayParts(guidance = false),
            // The mini player would cover the app's lists and keyboard.
            hasMedia = nowPlaying != null && !templates.coversMap,
        )
        val next = messages.place(base, playerPosition, mediaArea = if (openCard != null) base.appArea(fullScreenApps) else null)
        if (next != layout) {
            // Buttons may have moved under the finger.
            touch.cancel()
            layout = next
            statusPainter.setArea(next.map)
        }
        mapGestures.density = next.density
        val appArea = next.appArea(fullScreenApps)
        cards.forEach { it.place(appArea, next.density, next.uiScale) }
        placeHomes(base)
        // The map's areas come from the dashboard without the banner, so it doesn't shift for one.
        val ownCards = dashboardCards(base)
        templates.place(base.map, base.density, base.uiScale, ownCards, endInCard = base.nav.end != null)
        // The app's own card (a place list) and the message panel cover the map too; the map centres beside them.
        // The map moves for the panel once it has slid in, or once it has gone, not while it moves.
        val panel = messages.covered
        if (panel == mapPanel) {
            main.removeCallbacks(settlePanel)
            pendingPanel = mapPanel
        } else if (Motion.reduced) {
            mapPanel = panel
        } else if (panel != pendingPanel) {
            pendingPanel = panel
            main.removeCallbacks(settlePanel)
            main.postDelayed(settlePanel, if (panel != null) Motion.ENTER_MS else Motion.EXIT_MS)
        }
        val covering = listOfNotNull(templates.covered, mapPanel)
        val clear = if (covering.isEmpty()) {
            base.clear
        } else {
            ClearArea.largest(base.map, ownCards + covering, base.px(DashboardLayout.MARGIN_DP).roundToInt())
        }
        // The cards stay put while navigating, so the stable area is the visible one, short of the
        // map buttons' pill: the app puts its corner pieces (Vela's speed limit sign) in the stable
        // area's bottom right, which would be under the pill.
        val pill = templates.layout?.mapPill
        val margin = base.px(DashboardLayout.MARGIN_DP).roundToInt()
        val stable = if (pill != null && pill.left - margin > clear.left && pill.left < clear.right) {
            PixelRect(clear.left, clear.top, pill.left - margin - clear.left, clear.height)
        } else {
            clear
        }
        val frame = mapFrame ?: return
        bridge?.setAreas(visible = frame.onMap(clear), stable = frame.onMap(stable))
        mapClear = frame.onMap(clear)
        shareMap()
        render()
    }

    /** Full screen apps: where each one comes from and goes back to, on the floating dashboard [l]. */
    private fun placeHomes(l: DashboardLayout) {
        fun button(control: Control) = l.railButtons.firstOrNull { it.control == control }?.rect
        mediaPainter.cardMotion.home = l.player?.art ?: button(Control.MUSIC)
        phonePainter.cardMotion.home = l.clock
        launcherPainter.cardMotion.home = button(Control.APPS)
        panelPainter.cardMotion?.home = button(Control.MESSAGES)
    }

    /** Says what of the app's map the driver display may copy: nothing until the app draws, or once it stops. */
    private fun shareMap() {
        val frame = mapFrame
        val layer = appLayer
        val clear = mapClear
        if (stopped || statusShowing || frame == null || layer == null || clear == null) {
            layers.map = null
            return
        }
        val shared = layers.map
        if (shared == null || shared.layer !== layer || shared.clear != clear ||
            shared.width != frame.width || shared.height != frame.height
        ) {
            layers.map = MapSource(layer, frame.width, frame.height, clear)
        }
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
                status = phoneStatus,
                turnCardOpacity = turnCardOpacity,
                playerOpacity = playerOpacity,
                pressed = touch.pressed,
                mediaOpen = mediaScreen.isOpen,
                launcherOpen = launcher.isOpen,
                phoneOpen = phoneScreen.isOpen,
                docked = docked,
                call = phoneScreen.railChip,
                unread = messages.unreadCount,
                messagesOpen = messages.isOpen,
                banner = messages.bannerShowing,
                theme = theme,
                icons = railIcons(current),
            ),
        )
        launcher.inCall = phoneScreen.inCall
        if (launcher.isOpen) launcher.unread = messages.unreadByApp
        for (screen in screens) {
            screen.theme = theme
            screen.render()
        }
    }

    /**
     * The real apps' round icons for the rail: the navigation app, the music
     * app playing (or the one last opened full screen), and the messaging app
     * with the newest message. Cached, so this is cheap once a second.
     */
    private fun railIcons(l: DashboardLayout): RailIcons {
        val size = l.px(RAIL_ICON_DP).roundToInt()
        return RailIcons(
            maps = apps.circle(app?.component?.packageName, size),
            music = apps.circle(nowPlaying?.packageName ?: HostSettings.mediaApp(context), size),
            messages = apps.circle(messages.railApp, size),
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
            "touch: head unit ${touch.touchWidth}x${touch.touchHeight} -> visible area ${content.width}x${content.height} " +
                "in a ${geom.width}x${geom.height} frame at ${content.left},${content.top} (${touchReading()})",
        )
    }

    /** How touches are read now, for the log and the debug marker. */
    private fun touchReading(): String {
        val how = when {
            touch.mode == TouchMode.PIXELS -> "car's pixels, no scaling"
            touch.touchesIncludeMargins -> "whole frame"
            else -> "shown area"
        }
        return "${touch.mode.name.lowercase()}: $how"
    }

    override fun stop(onStopped: () -> Unit) {
        stopped = true
        shareApp()
        main.removeCallbacks(ticker)
        main.removeCallbacks(confirmMapTap)
        main.removeCallbacks(settlePanel)
        mapGestures.cancel()
        installedApps.stop()
        screens.forEach { it.stop() }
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
        layers.map = null
        appLayer?.let { layers.remove(it) }
        canvasLayers.forEach { it.removeFrom(layers) }
    }

    override fun release() {
        appLayer?.release()
        canvasLayers.forEach { it.release() }
    }

    /** Who a finger belongs to, decided where it lands. */
    private sealed interface TouchOwner {
        data object None : TouchOwner

        data object Dashboard : TouchOwner

        data object Clock : TouchOwner

        data object Map : TouchOwner

        class Screen(val screen: SceneScreen) : TouchOwner
    }

    private companion object {
        const val TAG = "rustauto"
        const val ACTION_POINTER_DOWN = 5
        const val TICK_MS = 1000L
        const val MIN_TICK_MS = 50L
        const val ACCESS_CHECK_TICKS = 5

        /** How often the phone's battery and signal are read, in ticks. */
        const val STATUS_TICKS = 10
        const val RAIL_ICON_DP = 40f
        const val NO_MAP_APP_TITLE = "Choose a navigation app"
        const val NO_MAP_APP_HINT = "Install one on your phone, then open it here from the apps button."
    }
}
