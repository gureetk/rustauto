package ca.gureet.rustauto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import ca.gureet.rustauto.carhost.CarProfiles
import ca.gureet.rustauto.carhost.HostSettings
import ca.gureet.rustauto.carhost.VideoSourceChoice
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.VideoGeometry
import ca.gureet.rustauto.phone.CallCenter
import ca.gureet.rustauto.phone.CallReturn
import ca.gureet.rustauto.projection.CoveredEdges
import ca.gureet.rustauto.projection.Scene
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service (`foregroundServiceType="connectedDevice"`) owning at most
 * one active AAP session (desk mode or USB), its [VideoEncoder], and the
 * [Scene] that decides what the car screen shows (the chosen car app, or the
 * test pattern).
 *
 * When a USB session ends with the cable still in, the next one is there at
 * once and waits for the car to start it, on the same [UsbConnection]
 * ([finishSession]). Stop ends that too; Reconnect starts it again.
 */
class RustAutoService : Service() {
    /** Why the phone ended a session. */
    private enum class Ending {
        STOP,

        /** To wait for the car to start another one. */
        RECONNECT,
    }

    private class ActiveSession(
        val id: Long,
        val handle: SessionHandle,
        val encoder: VideoEncoder,
        val source: VideoSourceChoice,
        val scene: Scene,
        val callReturn: CallReturn,
        /** The screen behind the steering wheel, when the setting is on. */
        val driverDisplay: DriverDisplay?,
        /** The USB connection it runs on ([UsbConnection.number]); null in desk mode. */
        val usbConnection: Int?,
        /** It follows another one on the same connection, so the car may never start it. */
        val waiting: Boolean,
        val released: AtomicBoolean = AtomicBoolean(false),
    ) {
        /** When the car started it (`SystemClock.uptimeMillis()`); null until then. */
        @Volatile
        var startedAt: Long? = null

        /** Set when the phone ends it. Main thread only. */
        var ending: Ending? = null

        /** Stops drawing and encoding on every screen. Any thread. */
        fun closeEncoders() {
            encoder.onClosed()
            driverDisplay?.encoder?.onClosed()
        }

        /** What becomes of the driver display is up to the car, if it's asked for at all. */
        val initialDriverDisplay: DriverDisplayState
            get() = if (driverDisplay == null) DriverDisplayState.OFF else DriverDisplayState.WAITING

        /** Whose settings it runs with: the last car's until this one says who it is. Main thread only. */
        var car: String? = null

        /** The map app is navigating a route. Main thread only. */
        var route = false

        /** Over USB, and nothing has happened in it yet. */
        val isIdle: Boolean
            get() = usbConnection != null && startedAt == null

        /** What the phone UI says the car screen shows before video starts. */
        fun initialCarAppStatus(context: Context): String = when (source) {
            VideoSourceChoice.TestPattern -> context.getString(R.string.host_settings_test_pattern)
            VideoSourceChoice.NoMapApp -> context.getString(R.string.status_no_map_app)
            is VideoSourceChoice.CarApp -> context.getString(R.string.status_app_waiting, source.label)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val nextSessionId = AtomicLong(1L)
    private var activeSession: ActiveSession? = null
    private val waitForCar = WaitForCar()
    private var notificationText = ""
    private var lastStartId = 0

    /** Counts what makes the answer to an earlier [reconnect] too late. */
    private var reopening = 0
    private var lastFrameUiUpdateMs = 0L

    /** The phone's call changed: it may be why the car shows its own screen ([CallReturn]). */
    private val callListener: () -> Unit = {
        activeSession?.let { session ->
            session.callReturn.onCall(CallCenter.current?.state, SystemClock.uptimeMillis())
            scheduleCallReturn(session)
        }
    }
    private val callReturnStep = Runnable { activeSession?.let { stepCallReturn(it) } }

    /**
     * Most settings are read when a session is created, and one that waits
     * for the car was created before they changed. So a new one takes its place.
     */
    private val applySettings = Runnable {
        activeSession?.takeIf { it.isIdle && it.ending == null }?.let { session ->
            Log.i(TAG, "The settings changed while waiting for the car")
            activeSession = null
            teardownSession(session)
            startUsbSession(waiting = session.waiting)
        }
    }
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        mainHandler.removeCallbacks(applySettings)
        if (activeSession?.isIdle == true) mainHandler.postDelayed(applySettings, SETTINGS_SETTLE_MS)
        activeSession?.let {
            it.scene.onSettingsChanged()
            it.driverDisplay?.show(HostSettings.driverDisplayOptions(this))
            tellNavigation(it)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        CallCenter.addListener(callListener)
        HostSettings.addListener(this, settingsListener)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START_DESK -> {
                startForegroundWithText(getString(R.string.desk_starting))
                startDeskSession()
            }
            ACTION_START_USB -> onUsbAttached()
            ACTION_RECONNECT -> reconnect()
            ACTION_STOP -> {
                reopening++
                endActiveSession(Ending.STOP)
            }
            ACTION_RESTART_PICTURE -> {
                val current = activeSession
                if (current == null) {
                    toast(R.string.restart_not_connected)
                    stopSelf()
                } else {
                    restartPicture(current.handle, from = intent.getStringExtra(EXTRA_FROM) ?: "phone")
                    toast(
                        when (SessionStatusStore.snapshot().screen) {
                            ScreenOwner.RUSTAUTO -> R.string.restart_restarting
                            ScreenOwner.CAR -> R.string.restart_asking
                            ScreenOwner.UNKNOWN -> R.string.restart_not_ready
                        },
                    )
                }
            }
            else -> {
                if (activeSession == null) {
                    stopSelf()
                }
            }
        }
        // The connection to the car is gone with the process, so there's nothing to come back for.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        reopening++
        CallCenter.removeListener(callListener)
        HostSettings.removeListener(this, settingsListener)
        mainHandler.removeCallbacks(callReturnStep)
        mainHandler.removeCallbacks(applySettings)
        val current = activeSession
        activeSession = null
        if (current != null) {
            teardownSession(current)
        }
        SessionStatusStore.update {
            it.copy(
                isRunning = false,
                waitingForCar = false,
                screen = ScreenOwner.UNKNOWN,
                driverDisplay = DriverDisplayState.OFF,
                sessionState = if (it.isRunning) "Stopped" else it.sessionState,
            )
        }
        super.onDestroy()
    }

    private fun startDeskSession() {
        if (activeSession != null) {
            Log.w(TAG, "Ignoring startDeskSession: a session is already active")
            return
        }
        if (!ensureIdentityLoaded()) {
            stopServiceCleanly()
            return
        }

        // Build the session (handle, encoder, callback) BEFORE the native start
        // call: Rust may deliver callbacks on its event thread before
        // nativeStartDesk returns.
        val session = newSession(usbConnection = null)
        val callback = createCallback(session)

        val rawHandle = try {
            RustAuto.nativeStartDesk(
                HostSettings.wheelKeys(this, null),
                HostSettings.driverDisplay(this, null) != DriverDisplayChoice.OFF,
                HostSettings.carOptions(this),
                callback,
            )
        } catch (err: Throwable) {
            Log.e(TAG, "nativeStartDesk threw", err)
            0L
        }
        if (rawHandle == 0L) {
            Log.e(TAG, "Could not start desk mode")
            failStart(session, getString(R.string.desk_failed))
            return
        }

        session.handle.attach(rawHandle)
        activeSession = session
        tellNavigation(session)

        val stateText = getString(R.string.desk_waiting)
        SessionStatusStore.update {
            it.copy(
                isRunning = true,
                overUsb = false,
                waitingForCar = false,
                sessionState = stateText,
                headUnit = "—",
                carId = null,
                videoInfo = "—",
                carApp = session.initialCarAppStatus(this),
                screen = ScreenOwner.UNKNOWN,
                driverDisplay = session.initialDriverDisplay,
                framesSent = 0L,
                // Keep the previous session's error: when the car restarts
                // projection after a failure, it's the only clue left.
            )
        }
        updateNotification(stateText)
    }

    /** The phone was plugged into a car, or the car restarted the connection. */
    private fun onUsbAttached() {
        waitForCar.reset()
        val current = activeSession
        if (current != null && current.usbConnection == UsbConnection.number && current.ending == null) {
            // Android can announce the same connection twice. If the car
            // starts over on it, the session finds out by itself.
            Log.i(TAG, "USB attached again, on the same connection: carrying on")
            startForegroundWithText(notificationText)
            return
        }
        startForegroundWithText(getString(R.string.usb_starting))
        if (current != null) {
            // A new accessory connection means the car started over (it
            // restarts projection after a failure). The old connection is
            // dead even if its session hasn't noticed yet, so replace it;
            // turning the new one away would leave the car talking to nobody.
            Log.w(TAG, "USB attached while a session was active; replacing the old session")
            activeSession = null
            teardownSession(current)
        }
        startUsbSession(waiting = false)
    }

    /**
     * Ends the session, if there is one, and waits for the car to start
     * another on the same connection: what a replug does, without the replug.
     */
    private fun reconnect() {
        val current = activeSession
        startForegroundWithText(if (current == null) getString(R.string.waiting_for_car) else notificationText)
        when {
            current == null -> {
                val asked = ++reopening
                UsbConnection.reopen(this) { problem ->
                    // Unless something else has happened since: Stop, a session, or another Reconnect.
                    if (asked == reopening && activeSession == null) onReopened(problem)
                }
            }
            current.isIdle -> toast(R.string.waiting_for_car_hint)
            current.usbConnection != null -> {
                endActiveSession(Ending.RECONNECT)
                toast(R.string.waiting_for_car_hint)
            }
        }
    }

    private fun onReopened(problem: String?) {
        if (problem == null) {
            waitForCar.reset()
            startUsbSession(waiting = true)
            if (activeSession != null) toast(R.string.waiting_for_car_hint)
        } else {
            Log.w(TAG, "Reconnect: $problem")
            SessionStatusStore.setLastError(problem)
            toast(R.string.reconnect_not_plugged_in)
            stopServiceCleanly()
        }
    }

    /**
     * Starts a session on the USB connection. With [waiting] it follows
     * another one there, and it's up to the car to start it: by itself, or
     * when the driver opens Android Auto on its screen.
     */
    private fun startUsbSession(waiting: Boolean) {
        if (!ensureIdentityLoaded()) {
            SessionStatusStore.update { it.copy(isRunning = false, waitingForCar = false) }
            stopServiceCleanly()
            return
        }

        val session = newSession(usbConnection = UsbConnection.number, waiting = waiting)
        val callback = createCallback(session)

        val rawHandle = try {
            RustAuto.nativeStartUsb(
                HostSettings.wheelKeys(this, null),
                HostSettings.driverDisplay(this, null) != DriverDisplayChoice.OFF,
                HostSettings.carOptions(this),
                callback,
            )
        } catch (err: Throwable) {
            Log.e(TAG, "nativeStartUsb threw", err)
            0L
        }
        if (rawHandle == 0L) {
            val msg = when {
                UsbConnection.isOpen -> getString(R.string.usb_start_failed)
                // The cable came out just now: not an error.
                waiting -> null
                else -> getString(R.string.usb_closed_early)
            }
            Log.e(TAG, "Could not start the USB session: ${msg ?: "unplugged"}")
            failStart(session, msg)
            return
        }

        session.handle.attach(rawHandle)
        activeSession = session
        tellNavigation(session)

        val stateText = if (waiting) getString(R.string.waiting_for_car) else getString(R.string.usb_connecting)
        SessionStatusStore.update {
            it.copy(
                isRunning = true,
                overUsb = true,
                waitingForCar = waiting,
                sessionState = stateText,
                headUnit = "—",
                carId = null,
                videoInfo = "—",
                carApp = if (waiting) getString(R.string.waiting_for_car_hint) else session.initialCarAppStatus(this),
                screen = ScreenOwner.UNKNOWN,
                driverDisplay = session.initialDriverDisplay,
                framesSent = 0L,
                // Keep the previous session's error: when the car restarts
                // projection after a failure, it's the only clue left.
            )
        }
        updateNotification(if (waiting) getString(R.string.waiting_for_car_hint) else stateText)
    }

    /** The chosen source, for the log. */
    private fun describe(source: VideoSourceChoice): String = when (source) {
        VideoSourceChoice.TestPattern -> "test pattern"
        VideoSourceChoice.NoMapApp -> "no navigation app"
        is VideoSourceChoice.CarApp -> LogNames.component(source.component)
    }

    private fun newSession(usbConnection: Int?, waiting: Boolean = false): ActiveSession {
        val sessionId = nextSessionId.getAndIncrement()
        val handle = SessionHandle()
        val encoder = createEncoder(sessionId, handle)
        // The car isn't known yet: most likely it's the last one.
        val car = CarProfiles.active(this)
        val source = HostSettings.load(this)
        val callReturn = CallReturn(CallCenter.current?.state)
        Log.i(TAG, "Car screen source: ${describe(source)}")
        val scene = Scene.create(
            context = this,
            choice = source,
            layers = encoder.layers,
            onCarAppStatus = { text ->
                if (activeSession?.id == sessionId) {
                    SessionStatusStore.update { it.copy(carApp = text) }
                }
            },
            onExitToCar = {
                Log.i(TAG, "Showing the car's own screen")
                callReturn.onExit(SystemClock.uptimeMillis())
                handle.exitToCar()
            },
            onRestartPicture = { restartPicture(handle, from = "car screen") },
            onNavigating = { route ->
                activeSession?.takeIf { it.id == sessionId }?.let {
                    it.route = route
                    tellNavigation(it)
                }
            },
            onTurn = { turn -> activeSession?.takeIf { it.id == sessionId }?.handle?.setTurn(turn) },
            onMapApp = { app -> activeSession?.takeIf { it.id == sessionId }?.driverDisplay?.onMapApp(app) },
        )
        val driverDisplay = if (!HostSettings.anyDriverDisplay(this)) {
            null
        } else {
            createDriverDisplay(sessionId, handle, encoder.layers, scene)
        }
        return ActiveSession(sessionId, handle, encoder, source, scene, callReturn, driverDisplay, usbConnection, waiting)
            .also { it.car = car }
    }

    private fun createDriverDisplay(sessionId: Long, handle: SessionHandle, mainLayers: LayerStack, scene: Scene): DriverDisplay {
        Log.i(TAG, "Asking the car for its driver display")
        return DriverDisplay(this, handle, mainLayers, scene::onMapCopy, HostSettings.driverDisplayOptions(this)) {
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    SessionStatusStore.setLastError(getString(R.string.driver_display_gave_up))
                }
            }
        }
    }

    /**
     * Tells the car whether rustauto navigates, and with a route or without:
     * only while the driver display is in use and the setting is on. With a
     * route claimed the car also gets its turns ([SessionHandle.setTurn]).
     */
    private fun tellNavigation(session: ActiveSession) {
        val display = session.driverDisplay ?: return
        val claimed = HostSettings.claimNavigation(this)
        display.showNavigation(claimed, session.route)
        session.handle.setNavigation(claimed, session.route)
    }

    /**
     * Restarts the video stream for a car screen that's stuck, or asks the
     * car to show rustauto again while it shows its own screen; everything
     * else (the connection, the car app, a call) carries on. [from] says
     * where it was asked for, for the log.
     */
    private fun restartPicture(handle: SessionHandle, from: String) {
        Log.i(TAG, "Restart picture: asked from the $from")
        handle.restartVideo()
    }

    private fun toast(text: Int) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun scheduleCallReturn(session: ActiveSession) {
        mainHandler.removeCallbacks(callReturnStep)
        val at = session.callReturn.nextAt ?: return
        mainHandler.postDelayed(callReturnStep, (at - SystemClock.uptimeMillis()).coerceAtLeast(0L))
    }

    /** Asks for the car's screen back when a call is over and the car kept it ([CallReturn]). */
    private fun stepCallReturn(session: ActiveSession) {
        if (!HostSettings.returnAfterCall(this)) return
        when (session.callReturn.step(SystemClock.uptimeMillis())) {
            CallReturn.Step.ASK -> {
                Log.i(TAG, "The call is over but the car still shows its own screen: asking it to show rustauto")
                session.handle.returnFromCar()
            }
            CallReturn.Step.GIVE_UP -> Log.i(TAG, "The car kept its own screen after the call")
            null -> Unit
        }
        scheduleCallReturn(session)
    }

    /** Cleans up a session whose native start failed (no handle to release). [msg] says why, if it matters. */
    private fun failStart(session: ActiveSession, msg: String?) {
        session.released.set(true)
        session.closeEncoders()
        session.scene.stop {}
        session.driverDisplay?.stop {}
        Thread({
            session.encoder.closeAndJoin(1_500L)
            session.driverDisplay?.release()
            session.scene.release()
        }, "rustauto-teardown").start()
        SessionStatusStore.update {
            it.copy(
                isRunning = false,
                waitingForCar = false,
                sessionState = if (msg == null) "Closed" else "Failed",
                lastError = msg ?: it.lastError,
            )
        }
        stopServiceCleanly()
    }

    private fun createEncoder(sessionId: Long, handle: SessionHandle): VideoEncoder {
        return VideoEncoder(
            sessionHandle = handle,
            layers = LayerStack(),
            tuning = { HostSettings.videoTuning(this) },
            onFrameSubmitted = { total ->
                val now = SystemClock.uptimeMillis()
                if (total == 1L || now - lastFrameUiUpdateMs >= FRAME_UI_THROTTLE_MS) {
                    lastFrameUiUpdateMs = now
                    mainHandler.post {
                        if (activeSession?.id == sessionId) {
                            SessionStatusStore.update { it.copy(framesSent = total) }
                        }
                    }
                }
            },
            onGaveUp = {
                mainHandler.post {
                    if (activeSession?.id == sessionId) {
                        SessionStatusStore.setLastError(getString(R.string.picture_gave_up))
                    }
                }
            },
        )
    }

    private fun createCallback(session: ActiveSession): RustAutoCallback = object : RustAutoCallback {
        private val sessionId = session.id

        override fun onStateChanged(state: String) {
            // The first change is the car's request to start.
            if (session.startedAt == null && state != STATE_CLOSED) session.startedAt = SystemClock.uptimeMillis()
            // Fast handoff to main thread; never block the Rust event thread.
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    SessionStatusStore.update {
                        it.copy(
                            sessionState = state,
                            waitingForCar = false,
                            carApp = if (it.waitingForCar) session.initialCarAppStatus(this@RustAutoService) else it.carApp,
                        )
                    }
                    updateNotification(getString(R.string.notification_state, state))
                }
            }
        }

        override fun onHeadUnitInfo(name: String, model: String, identity: String, touchWidth: Int, touchHeight: Int) {
            val formatted = listOf(name, model).filter { it.isNotBlank() }.joinToString(" / ")
                .ifEmpty { getString(R.string.status_unknown) }
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    onCar(CarProfiles.seen(this@RustAutoService, identity, name, model))
                    session.scene.onTouchScreen(touchWidth, touchHeight)
                    SessionStatusStore.update { it.copy(headUnit = formatted, carId = session.car) }
                }
            }
        }

        /** The car said who it is. Main thread. */
        private fun onCar(car: String) {
            if (car != session.car) {
                session.car = car
                Log.i(TAG, "Another car than last time: using its settings")
                session.scene.onCarChanged(HostSettings.load(this@RustAutoService, car))
            }
            val display = session.driverDisplay ?: return
            display.show(HostSettings.driverDisplayOptions(this@RustAutoService, car))
            if (HostSettings.driverDisplay(this@RustAutoService, car) == DriverDisplayChoice.OFF) {
                showDriverDisplay(DriverDisplayState.OFF)
            }
            tellNavigation(session)
        }

        override fun onTouch(action: Int, actionIndex: Int, pointers: IntArray) {
            // Timed on arrival, before the hop to the main thread, for fling speeds.
            val timeMs = SystemClock.uptimeMillis()
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    session.scene.onTouch(action, actionIndex, pointers, timeMs)
                }
            }
        }

        override fun onKey(code: Int, down: Boolean, longPress: Boolean) {
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    session.scene.onKey(code, down, longPress)
                }
            }
        }

        override fun onNightMode(night: Boolean) {
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    session.scene.onCarNight(night)
                }
            }
        }

        override fun onVideoStarted(
            width: Int,
            height: Int,
            fps: Int,
            maxUnacked: Int,
            marginWidth: Int,
            marginHeight: Int,
            marginLeft: Int,
            marginTop: Int,
            dpi: Int,
            h265: Boolean,
        ) {
            val codec = if (h265) VideoCodec.H265 else VideoCodec.H264
            session.encoder.onVideoStarted(codec, width, height, fps, maxUnacked)
            val geometry = VideoGeometry.fromHeadUnit(
                width, height, marginWidth, marginHeight, dpi, marginLeft, marginTop,
            )
            val content = geometry.content
            val info = getString(
                R.string.status_video,
                width, height, fps, geometry.dpi, content.width, content.height, maxUnacked,
            )
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    session.callReturn.onVideoStarted()
                    scheduleCallReturn(session)
                    session.car?.let {
                        CarProfiles.saveScreen(this@RustAutoService, it, content.width, content.height, driverDisplay = false)
                    }
                    session.scene.onVideoStarted(geometry, fps.coerceAtLeast(1))
                    SessionStatusStore.update { it.copy(videoInfo = info, screen = ScreenOwner.RUSTAUTO) }
                    updateNotification(getString(R.string.notification_streaming, width, height, fps))
                }
            }
        }

        override fun onKeyframeNeeded() {
            session.encoder.onKeyframeNeeded()
        }

        override fun onVideoPaused() {
            session.encoder.onVideoPaused()
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    SessionStatusStore.update {
                        it.copy(videoInfo = getString(R.string.status_video_paused, it.videoInfo))
                    }
                }
            }
        }

        override fun onCarScreen(transient: Boolean) {
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    Log.i(TAG, "The car is showing its own screen${if (transient) " for a moment" else ""}")
                    session.callReturn.onCarScreen(transient, SystemClock.uptimeMillis())
                    scheduleCallReturn(session)
                    SessionStatusStore.update { it.copy(screen = ScreenOwner.CAR) }
                    updateNotification(getString(R.string.car_own_screen))
                }
            }
        }

        override fun onVideoWindow(available: Int) {
            session.encoder.onVideoWindow(available)
        }

        override fun onFrameRejected(isError: Boolean, reason: String) {
            session.encoder.onFrameRejected()
            if (!isError) return
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    SessionStatusStore.setLastError("Frame rejected: $reason")
                }
            }
        }

        /** Set just before each [onDriverDisplayStarted], on the same thread. */
        private var driverDisplayCovered = CoveredEdges()

        override fun onDriverDisplayCovered(left: Int, top: Int, right: Int, bottom: Int) {
            driverDisplayCovered = CoveredEdges(left, top, right, bottom)
        }

        override fun onDriverDisplayStarted(
            width: Int,
            height: Int,
            fps: Int,
            maxUnacked: Int,
            marginWidth: Int,
            marginHeight: Int,
            marginLeft: Int,
            marginTop: Int,
            dpi: Int,
            h265: Boolean,
        ) {
            val display = session.driverDisplay ?: return
            val covered = driverDisplayCovered
            val codec = if (h265) VideoCodec.H265 else VideoCodec.H264
            display.encoder.onVideoStarted(codec, width, height, fps, maxUnacked)
            val geometry = VideoGeometry.fromHeadUnit(
                width, height, marginWidth, marginHeight, dpi, marginLeft, marginTop,
            )
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    session.car?.let {
                        val shown = geometry.content
                        CarProfiles.saveScreen(this@RustAutoService, it, shown.width, shown.height, driverDisplay = true)
                    }
                    display.onStarted(geometry, covered)
                    showDriverDisplay(DriverDisplayState.SHOWING)
                }
            }
        }

        override fun onDriverDisplayKeyframeNeeded() {
            session.driverDisplay?.encoder?.onKeyframeNeeded()
        }

        override fun onDriverDisplayPaused() {
            session.driverDisplay?.encoder?.onVideoPaused()
            mainHandler.post {
                session.driverDisplay?.onHidden()
                showDriverDisplay(DriverDisplayState.HIDDEN)
            }
        }

        override fun onDriverDisplayWindow(available: Int) {
            session.driverDisplay?.encoder?.onVideoWindow(available)
        }

        // Rust has logged why.
        override fun onDriverDisplayFrameRejected(isError: Boolean, reason: String) {
            session.driverDisplay?.encoder?.onFrameRejected()
        }

        override fun onDriverDisplayUnavailable() {
            session.driverDisplay?.encoder?.onVideoPaused()
            mainHandler.post {
                session.driverDisplay?.onHidden()
                showDriverDisplay(DriverDisplayState.UNAVAILABLE)
            }
        }

        /** Main thread. */
        private fun showDriverDisplay(state: DriverDisplayState) {
            if (activeSession?.id == sessionId) {
                SessionStatusStore.update { it.copy(driverDisplay = state) }
            }
        }

        override fun onClosed(end: Int, cause: String) {
            // Immediately tell encoder to stop drawing/draining on its own threads.
            session.closeEncoders()
            val sessionEnd = SessionEnd.fromCode(end)
            Log.w(TAG, "Session closed ($sessionEnd): $cause")
            mainHandler.post { UsbStateLog.logNow(applicationContext, "session closed") }
            // The car never started this one, which says nothing about the one before it.
            val waitedInVain = session.waiting && session.startedAt == null
            if (!waitedInVain) {
                val appContext = applicationContext
                Thread({ LogExport.saveSessionLog(appContext, cause) }, "rustauto-log-save").start()
            }
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    val error = "${LocalTime.now().format(ERROR_TIME)} $cause"
                    finishSession(session, STATE_CLOSED, error.takeIf { sessionEnd.isError && !waitedInVain })
                }
            }
        }
    }

    /** Says goodbye to the car. The session is over when it answers ([finishSession]). */
    private fun endActiveSession(ending: Ending) {
        val current = activeSession
        if (current == null) {
            stopServiceCleanly()
            return
        }
        Log.i(TAG, "Ending the session from the phone: ${ending.name.lowercase()}")
        current.ending = ending
        current.closeEncoders()
        current.handle.stop()
        val stateText = getString(if (ending == Ending.RECONNECT) R.string.status_reconnecting else R.string.status_stopping)
        SessionStatusStore.update { it.copy(sessionState = stateText) }
        updateNotification(stateText)

        // Fallback cleanup if a USB head unit ignores SHUTDOWN_REQUEST while
        // the cable remains plugged in.
        val targetId = current.id
        mainHandler.postDelayed({
            val stillActive = activeSession
            if (stillActive != null && stillActive.id == targetId) {
                finishSession(stillActive, "Stopped", error = null)
            }
        }, STOP_FALLBACK_TIMEOUT_MS)
    }

    /**
     * The session is over. Another one takes its place and waits for the car
     * if the cable is still in, unless the user pressed Stop; otherwise the
     * service stops.
     */
    private fun finishSession(session: ActiveSession, state: String, error: String?) {
        activeSession = null
        teardownSession(session)
        SessionStatusStore.update {
            it.copy(
                isRunning = false,
                waitingForCar = false,
                screen = ScreenOwner.UNKNOWN,
                driverDisplay = DriverDisplayState.OFF,
                sessionState = state,
                lastError = error ?: it.lastError,
            )
        }
        if (waitsForNext(session)) startUsbSession(waiting = true) else stopServiceCleanly()
    }

    private fun waitsForNext(ended: ActiveSession): Boolean {
        if (ended.usbConnection == null || ended.ending == Ending.STOP || !UsbConnection.isOpen) return false
        if (ended.ending == Ending.RECONNECT) {
            waitForCar.reset()
            return true
        }
        val ranMs = ended.startedAt?.let { SystemClock.uptimeMillis() - it } ?: 0L
        val wait = waitForCar.onEnded(ranMs)
        if (!wait) Log.w(TAG, "The last ${WaitForCar.MAX_SHORT} sessions ended within seconds: not waiting for another")
        return wait
    }

    private fun teardownSession(session: ActiveSession) {
        if (!session.released.compareAndSet(false, true)) {
            return
        }
        session.closeEncoders()
        session.handle.stop()
        // Tell the car app its surface is going away before the surface is
        // freed, so it isn't drawing into a dead surface.
        val appsStopped = CountDownLatch(2)
        session.scene.stop { appsStopped.countDown() }
        session.driverDisplay?.stop { appsStopped.countDown() } ?: appsStopped.countDown()
        // Release MediaCodec and GL off the main thread, then free the Rust
        // handle once the encoder drain thread can no longer call
        // nativeSubmitVideo.
        Thread({
            try {
                appsStopped.await(SCENE_STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            session.encoder.closeAndJoin(1_500L)
            session.driverDisplay?.release()
            session.scene.release()
            session.handle.release()
        }, "rustauto-teardown").start()
    }

    private fun ensureIdentityLoaded(): Boolean {
        return when (val res = IdentityStorage.loadSavedIntoNative(this)) {
            is IdentityStorage.LoadResult.Loaded -> {
                SessionStatusStore.setCertificate(res.displayName, res.notAfter)
                true
            }
            IdentityStorage.LoadResult.Missing -> {
                val msg = getString(R.string.cert_missing, getString(R.string.btn_import_cert))
                SessionStatusStore.update {
                    it.copy(certificateLabel = null, certificateNotAfter = null, lastError = msg)
                }
                false
            }
            is IdentityStorage.LoadResult.Failure -> {
                SessionStatusStore.setLastError(res.message)
                false
            }
        }
    }

    private fun stopServiceCleanly() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Unless the car has restarted the connection and the command for that is on its way.
        stopSelf(lastStartId)
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
        }
        nm.createNotificationChannel(channel)
    }

    private fun startForegroundWithText(text: String) {
        notificationText = text
        val notification = buildNotification(text)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
    }

    private fun updateNotification(text: String) {
        notificationText = text
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RustAutoService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val restartIntent = PendingIntent.getService(
            this,
            2,
            restartPictureIntent(this, from = "notification"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val reconnectIntent = PendingIntent.getService(
            this,
            3,
            reconnectIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val status = SessionStatusStore.snapshot()
        val restartLabel = when (status.screen) {
            ScreenOwner.CAR -> R.string.show_on_car
            else -> R.string.restart_picture
        }

        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
        if (!status.waitingForCar) {
            builder.addAction(0, getString(restartLabel), restartIntent)
            if (status.overUsb) builder.addAction(0, getString(R.string.notification_action_reconnect), reconnectIntent)
        }
        return builder
            .addAction(0, getString(R.string.notification_action_stop), stopIntent)
            .build()
    }

    companion object {
        private const val TAG = "rustauto"
        private val ERROR_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
        private const val NOTIFICATION_CHANNEL_ID = "rustauto_session"
        private const val NOTIFICATION_ID = 1001
        private const val FRAME_UI_THROTTLE_MS = 200L
        private const val STOP_FALLBACK_TIMEOUT_MS = 3_000L

        /** Sliders in the settings change them many times a second. */
        private const val SETTINGS_SETTLE_MS = 500L

        /** The last state of every session, as Rust calls it. */
        private const val STATE_CLOSED = "Closed"

        /** Upper bound on waiting for the car app to let go of its surface. */
        private const val SCENE_STOP_TIMEOUT_MS = 1_000L

        const val ACTION_START_DESK = "ca.gureet.rustauto.action.START_DESK"
        const val ACTION_START_USB = "ca.gureet.rustauto.action.START_USB"
        const val ACTION_RECONNECT = "ca.gureet.rustauto.action.RECONNECT"
        const val ACTION_STOP = "ca.gureet.rustauto.action.STOP"
        const val ACTION_RESTART_PICTURE = "ca.gureet.rustauto.action.RESTART_PICTURE"

        /** Where a [ACTION_RESTART_PICTURE] was asked for, for the log. */
        const val EXTRA_FROM = "ca.gureet.rustauto.extra.FROM"

        fun startDeskMode(context: Context) {
            val intent = Intent(context, RustAutoService::class.java).apply {
                action = ACTION_START_DESK
            }
            context.startForegroundService(intent)
        }

        /** Runs a session on the connection [UsbConnection] just opened. */
        fun startUsbMode(context: Context) {
            val intent = Intent(context, RustAutoService::class.java).apply {
                action = ACTION_START_USB
            }
            context.startForegroundService(intent)
        }

        /** Starts over with the car without a replug, whether a session is running or not. */
        fun reconnect(context: Context) {
            context.startForegroundService(reconnectIntent(context))
        }

        private fun reconnectIntent(context: Context): Intent =
            Intent(context, RustAutoService::class.java).apply {
                action = ACTION_RECONNECT
            }

        fun stopSession(context: Context) {
            val intent = Intent(context, RustAutoService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        /** Restarts the picture on the car screen, or asks the car to show it, from the phone app. */
        fun restartPicture(context: Context) {
            context.startService(restartPictureIntent(context, from = "phone app"))
        }

        private fun restartPictureIntent(context: Context, from: String): Intent =
            Intent(context, RustAutoService::class.java).apply {
                action = ACTION_RESTART_PICTURE
                putExtra(EXTRA_FROM, from)
            }
    }
}
