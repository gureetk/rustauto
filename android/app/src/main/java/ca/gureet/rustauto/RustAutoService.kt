package ca.gureet.rustauto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import ca.gureet.rustauto.carhost.HostSettings
import ca.gureet.rustauto.carhost.VideoSourceChoice
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.VideoGeometry
import ca.gureet.rustauto.phone.CallCenter
import ca.gureet.rustauto.phone.CallReturn
import ca.gureet.rustauto.projection.Scene
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service (`foregroundServiceType="connectedDevice"`) owning at most
 * one active AAP session (TCP desk mode or USB accessory fd), its
 * [VideoEncoder], and the [Scene] that decides what the car screen shows (the
 * chosen car app, or the test pattern).
 */
class RustAutoService : Service() {
    private class ActiveSession(
        val id: Long,
        val handle: SessionHandle,
        val encoder: VideoEncoder,
        val source: VideoSourceChoice,
        val scene: Scene,
        val callReturn: CallReturn,
        val released: AtomicBoolean = AtomicBoolean(false),
    ) {
        /** What the phone UI says the car screen shows before video starts. */
        val initialCarAppStatus: String
            get() = when (source) {
                VideoSourceChoice.TestPattern -> "Test pattern"
                is VideoSourceChoice.CarApp -> "${source.label}: waiting for the head unit"
            }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val nextSessionId = AtomicLong(1L)
    private var activeSession: ActiveSession? = null
    private var lastFrameUiUpdateMs = 0L

    /** The phone's call changed: it may be why the car shows its own screen ([CallReturn]). */
    private val callListener: () -> Unit = {
        activeSession?.let { session ->
            session.callReturn.onCall(CallCenter.current?.state, SystemClock.uptimeMillis())
            scheduleCallReturn(session)
        }
    }
    private val callReturnStep = Runnable { activeSession?.let { stepCallReturn(it) } }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        CallCenter.addListener(callListener)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_TCP -> {
                val port = intent.getIntExtra(EXTRA_TCP_PORT, DEFAULT_DESK_PORT)
                startForegroundWithText("Starting desk mode on 127.0.0.1:$port...")
                startTcpSession(port)
            }
            ACTION_START_USB -> {
                val fd = intent.getIntExtra(EXTRA_USB_FD, -1)
                startForegroundWithText("Starting USB accessory session...")
                startUsbSession(fd)
            }
            ACTION_STOP -> {
                stopActiveSession(userRequested = true)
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
        // Never redeliver an intent containing a raw USB fd integer after restart.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        CallCenter.removeListener(callListener)
        mainHandler.removeCallbacks(callReturnStep)
        val current = activeSession
        activeSession = null
        if (current != null) {
            teardownSession(current)
        }
        SessionStatusStore.update {
            it.copy(
                isRunning = false,
                screen = ScreenOwner.UNKNOWN,
                sessionState = if (it.isRunning) "Stopped" else it.sessionState,
            )
        }
        super.onDestroy()
    }

    private fun startTcpSession(port: Int) {
        if (activeSession != null) {
            Log.w(TAG, "Ignoring startTcpSession: a session is already active")
            return
        }
        if (!ensureIdentityLoaded()) {
            stopServiceCleanly()
            return
        }

        // Build the session (handle, encoder, callback) BEFORE the native start
        // call: Rust may deliver callbacks on its event thread before
        // nativeStartTcp returns.
        val session = newSession()
        val callback = createCallback(session)

        val rawHandle = try {
            RustAuto.nativeStartTcp(port, HostSettings.wheelKeys(this), callback)
        } catch (err: Throwable) {
            Log.e(TAG, "nativeStartTcp threw", err)
            0L
        }
        if (rawHandle == 0L) {
            val msg = "Failed to bind desk TCP port $port (check certificate and port availability)"
            Log.e(TAG, msg)
            failStart(session, msg)
            return
        }

        session.handle.attach(rawHandle)
        activeSession = session

        val stateText = "Listening on 127.0.0.1:$port"
        SessionStatusStore.update {
            it.copy(
                isRunning = true,
                sessionState = stateText,
                headUnit = "—",
                videoInfo = "—",
                carApp = session.initialCarAppStatus,
                screen = ScreenOwner.UNKNOWN,
                framesSent = 0L,
                // Keep the previous session's error: when the car restarts
                // projection after a failure, it's the only clue left.
            )
        }
        updateNotification(stateText)
    }

    private fun startUsbSession(fd: Int) {
        if (fd < 0) {
            val msg = "USB attach failed: invalid file descriptor"
            Log.e(TAG, msg)
            SessionStatusStore.setLastError(msg)
            stopServiceCleanly()
            return
        }
        val stale = activeSession
        if (stale != null) {
            // A new accessory connection means the car started over (it
            // restarts projection after a failure). The old connection is
            // dead even if its session hasn't noticed yet, so replace it;
            // turning the new one away would leave the car talking to nobody.
            Log.w(TAG, "USB attached while a session was active; replacing the old session")
            activeSession = null
            teardownSession(stale)
        }
        if (!ensureIdentityLoaded()) {
            closeDetachedFd(fd)
            stopServiceCleanly()
            return
        }

        val session = newSession()
        val callback = createCallback(session)

        // Rust ALWAYS takes ownership of `fd` inside `nativeStartUsb` and closes
        // it once even if startup returns 0.
        val rawHandle = try {
            RustAuto.nativeStartUsb(fd, HostSettings.wheelKeys(this), callback)
        } catch (err: Throwable) {
            Log.e(TAG, "nativeStartUsb threw", err)
            0L
        }
        if (rawHandle == 0L) {
            val msg = "Failed to start USB session (check imported certificate)"
            Log.e(TAG, msg)
            failStart(session, msg)
            return
        }

        session.handle.attach(rawHandle)
        activeSession = session

        val stateText = "USB attached (awaiting handshake)"
        SessionStatusStore.update {
            it.copy(
                isRunning = true,
                sessionState = stateText,
                headUnit = "—",
                videoInfo = "—",
                carApp = session.initialCarAppStatus,
                screen = ScreenOwner.UNKNOWN,
                framesSent = 0L,
                // Keep the previous session's error: when the car restarts
                // projection after a failure, it's the only clue left.
            )
        }
        updateNotification(stateText)
    }

    private fun newSession(): ActiveSession {
        val sessionId = nextSessionId.getAndIncrement()
        val handle = SessionHandle()
        val encoder = createEncoder(sessionId, handle)
        val source = HostSettings.load(this)
        val callReturn = CallReturn(CallCenter.current?.state)
        Log.i(TAG, "Car screen source: $source")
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
        )
        return ActiveSession(sessionId, handle, encoder, source, scene, callReturn)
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

    /** Cleans up a session whose native start failed (no handle to release). */
    private fun failStart(session: ActiveSession, msg: String) {
        session.released.set(true)
        session.encoder.onClosed()
        session.scene.stop {}
        Thread({
            session.encoder.closeAndJoin(1_500L)
            session.scene.release()
        }, "rustauto-teardown").start()
        SessionStatusStore.update {
            it.copy(
                isRunning = false,
                sessionState = "Failed",
                lastError = msg,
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
            onEncoderError = { msg ->
                mainHandler.post {
                    if (activeSession?.id == sessionId) {
                        SessionStatusStore.setLastError(msg)
                    }
                }
            },
        )
    }

    private fun createCallback(session: ActiveSession): RustAutoCallback = object : RustAutoCallback {
        private val sessionId = session.id

        override fun onStateChanged(state: String) {
            // Fast handoff to main thread; never block the Rust event thread.
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    SessionStatusStore.update { it.copy(sessionState = state) }
                    updateNotification("State: $state")
                }
            }
        }

        override fun onHeadUnitInfo(name: String, model: String, touchWidth: Int, touchHeight: Int) {
            val formatted = listOf(name, model).filter { it.isNotBlank() }.joinToString(" / ")
                .ifEmpty { "Unknown" }
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    session.scene.onTouchScreen(touchWidth, touchHeight)
                    SessionStatusStore.update { it.copy(headUnit = formatted) }
                }
            }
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
            dpi: Int,
        ) {
            session.encoder.onVideoStarted(width, height, fps, maxUnacked)
            val geometry = VideoGeometry.fromHeadUnit(width, height, marginWidth, marginHeight, dpi)
            val content = geometry.content
            val info = "${width}x${height} @ ${fps} fps, ${geometry.dpi} dpi, " +
                "visible ${content.width}x${content.height} (window=$maxUnacked)"
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    session.callReturn.onVideoStarted()
                    scheduleCallReturn(session)
                    session.scene.onVideoStarted(geometry, fps.coerceAtLeast(1))
                    SessionStatusStore.update { it.copy(videoInfo = info, screen = ScreenOwner.RUSTAUTO) }
                    updateNotification("Streaming ${width}x${height} @ ${fps}fps")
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
                        it.copy(videoInfo = "${it.videoInfo} (paused)")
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

        override fun onFrameRejected(reason: String) {
            session.encoder.onFrameRejected()
            mainHandler.post {
                if (activeSession?.id == sessionId) {
                    SessionStatusStore.setLastError("Frame rejected: $reason")
                }
            }
        }

        override fun onClosed(cause: String) {
            // Immediately tell encoder to stop drawing/draining on its own threads.
            session.encoder.onClosed()
            Log.w(TAG, "Session closed: $cause")
            val appContext = applicationContext
            Thread({ LogExport.saveSessionLog(appContext, cause) }, "rustauto-log-save").start()
            mainHandler.post {
                val current = activeSession
                if (current != null && current.id == sessionId) {
                    activeSession = null
                    teardownSession(current)
                    val isNormalLocalStop = cause.contains("local shutdown", ignoreCase = true)
                    SessionStatusStore.update {
                        it.copy(
                            isRunning = false,
                            screen = ScreenOwner.UNKNOWN,
                            sessionState = "Closed",
                            lastError = if (isNormalLocalStop) {
                                it.lastError
                            } else {
                                "${LocalTime.now().format(ERROR_TIME)} $cause"
                            },
                        )
                    }
                    stopServiceCleanly()
                }
            }
        }
    }

    private fun stopActiveSession(userRequested: Boolean) {
        val current = activeSession
        if (current == null) {
            stopServiceCleanly()
            return
        }
        Log.i(TAG, "Stopping active session (userRequested=$userRequested)")
        current.encoder.onClosed()
        current.handle.stop()
        SessionStatusStore.update { it.copy(sessionState = "Stopping...") }
        updateNotification("Stopping...")

        // Fallback cleanup if a USB head unit ignores SHUTDOWN_REQUEST while
        // the cable remains plugged in.
        val targetId = current.id
        mainHandler.postDelayed({
            val stillActive = activeSession
            if (stillActive != null && stillActive.id == targetId) {
                activeSession = null
                teardownSession(stillActive)
                SessionStatusStore.update {
                    it.copy(
                        isRunning = false,
                        screen = ScreenOwner.UNKNOWN,
                        sessionState = "Stopped",
                    )
                }
                stopServiceCleanly()
            }
        }, STOP_FALLBACK_TIMEOUT_MS)
    }

    private fun teardownSession(session: ActiveSession) {
        if (!session.released.compareAndSet(false, true)) {
            return
        }
        session.encoder.onClosed()
        session.handle.stop()
        // Tell the car app its surface is going away before the surface is
        // freed, so it isn't drawing into a dead surface.
        val sceneStopped = CountDownLatch(1)
        session.scene.stop { sceneStopped.countDown() }
        // Release MediaCodec and GL off the main thread, then free the Rust
        // handle once the encoder drain thread can no longer call
        // nativeSubmitVideo.
        Thread({
            try {
                sceneStopped.await(SCENE_STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            session.encoder.closeAndJoin(1_500L)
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
                val msg = "No certificate imported. Tap 'Import certificate' first."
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
        stopSelf()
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
        val notification = buildNotification(text)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
    }

    private fun updateNotification(text: String) {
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

        val restartLabel = when (SessionStatusStore.snapshot().screen) {
            ScreenOwner.CAR -> R.string.show_on_car
            else -> R.string.restart_picture
        }

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, getString(restartLabel), restartIntent)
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

        /** Upper bound on waiting for the car app to let go of its surface. */
        private const val SCENE_STOP_TIMEOUT_MS = 1_000L

        const val DEFAULT_DESK_PORT = 5277
        const val ACTION_START_TCP = "ca.gureet.rustauto.action.START_TCP"
        const val ACTION_START_USB = "ca.gureet.rustauto.action.START_USB"
        const val ACTION_STOP = "ca.gureet.rustauto.action.STOP"
        const val ACTION_RESTART_PICTURE = "ca.gureet.rustauto.action.RESTART_PICTURE"
        const val EXTRA_TCP_PORT = "ca.gureet.rustauto.extra.TCP_PORT"
        const val EXTRA_USB_FD = "ca.gureet.rustauto.extra.USB_FD"

        /** Where a [ACTION_RESTART_PICTURE] was asked for, for the log. */
        const val EXTRA_FROM = "ca.gureet.rustauto.extra.FROM"

        fun startDeskMode(context: Context, port: Int = DEFAULT_DESK_PORT) {
            val intent = Intent(context, RustAutoService::class.java).apply {
                action = ACTION_START_TCP
                putExtra(EXTRA_TCP_PORT, port)
            }
            context.startForegroundService(intent)
        }

        fun startUsbMode(context: Context, detachedFd: Int) {
            val intent = Intent(context, RustAutoService::class.java).apply {
                action = ACTION_START_USB
                putExtra(EXTRA_USB_FD, detachedFd)
            }
            context.startForegroundService(intent)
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

        fun closeDetachedFd(fd: Int) {
            if (fd < 0) return
            runCatching {
                ParcelFileDescriptor.adoptFd(fd).close()
            }.onFailure { err ->
                Log.w(TAG, "Failed to close detached fd $fd", err)
            }
        }
    }
}
