@file:SuppressLint("RestrictedApi")

package dev.rustauto.app.carhost

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.car.app.AppInfo
import androidx.car.app.FailureResponse
import androidx.car.app.HandshakeInfo
import androidx.car.app.IAppManager
import androidx.car.app.ICarApp
import androidx.car.app.IOnDoneCallback
import androidx.car.app.ISurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.TemplateWrapper
import androidx.car.app.serialization.Bundleable
import androidx.car.app.versioning.CarAppApiLevels
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min

/**
 * Feasibility spike: act as a Car App Library host for one third-party
 * `CarAppService` (Vela Maps first) and check whether it accepts us and draws.
 *
 * Steps, each waiting for the app's reply before the next:
 * bind → getAppInfo → onHandshakeCompleted (the app's HostValidator runs here)
 * → onAppCreate → onAppStart → onAppResume → getManager("app") → getTemplate.
 * When the app registers a surface callback we hand it an [ImageReader]
 * surface and count the frames it draws.
 *
 * Not production code: no reconnects, no touch, one fixed screen size.
 * Everything runs on the main thread except the ImageReader callbacks.
 */
class CarAppProbe(
    private val context: Context,
    private val target: ComponentName,
    private val listener: Listener,
) {
    interface Listener {
        /** One line of progress, on the main thread. */
        fun onLog(line: String)

        /** A copy of a recent frame, at most twice a second, on the main thread. */
        fun onFrame(bitmap: Bitmap, framesSoFar: Long, looksDrawn: Boolean)
    }

    private val main = Handler(Looper.getMainLooper())
    private val startedAt = SystemClock.elapsedRealtime()
    private var carApp: ICarApp? = null
    private var appManager: IAppManager? = null
    private var surfaceCallback: ISurfaceCallback? = null
    private var bound = false
    private var stopped = false

    private val frameThread = HandlerThread("carhost-frames").apply { start() }
    private val frameHandler = Handler(frameThread.looper)
    private val imageReader: ImageReader =
        ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 3)

    // Touched only on frameThread.
    private var frames = 0L
    private var lastPreviewAt = 0L
    private var savedFirst = false

    private val events: HostBinders.Events = object : HostBinders.Events {
        override fun startCarApp(intent: Intent?) = post { log("app called startCarApp($intent)") }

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

        override fun finish() = post { log("app called finish()") }

        override fun invalidate() = post {
            log("app called invalidate(), fetching its template again")
            fetchTemplate()
        }

        override fun showToast(text: CharSequence?, duration: Int) = post { log("app toast: \"$text\"") }

        override fun setSurfaceCallback(callback: ISurfaceCallback?) = post { onSurfaceCallback(callback) }

        override fun other(call: String) = post { log("app called $call") }

        override fun updateTrip(trip: Bundleable?) = post {
            val obj = runCatching { trip?.get() }
            log("app sent updateTrip: ${obj.getOrNull()?.javaClass?.simpleName ?: obj.exceptionOrNull()}")
        }
    }

    private val carHost: HostBinders.CarHost = HostBinders.CarHost(events)
    private val appHost: HostBinders.AppHost = HostBinders.AppHost(events)
    private val navigationHost: HostBinders.NavigationHost = HostBinders.NavigationHost(events)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            log("bound to ${name.flattenToShortString()}")
            carApp = ICarApp.Stub.asInterface(service)
            requestAppInfo()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            log("FAIL: the app's process died or disconnected")
            carApp = null
        }

        override fun onBindingDied(name: ComponentName) {
            log("FAIL: binding died")
        }

        override fun onNullBinding(name: ComponentName) {
            log("FAIL: the app returned no binder from onBind")
        }
    }

    fun start() {
        log("host package ${context.packageName}, host car API level ${CarAppApiLevels.getLatest()}")
        log("surface ${WIDTH}x$HEIGHT at $DPI dpi")
        imageReader.setOnImageAvailableListener({ reader -> onImage(reader) }, frameHandler)
        val intent = Intent(CAR_APP_SERVICE_ACTION).setComponent(target)
        bound = try {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            log("FAIL: bindService threw $e")
            false
        }
        if (!bound) log("FAIL: bindService returned false (not installed, or not visible to us?)")
    }

    fun stop() {
        if (stopped) return
        stopped = true
        val app = carApp
        val cb = surfaceCallback
        runCatching {
            cb?.onSurfaceDestroyed(Bundleable.create(surfaceContainer()), done("onSurfaceDestroyed"))
            app?.onAppPause(done("onAppPause"))
            app?.onAppStop(done("onAppStop"))
        }
        if (bound) runCatching { context.unbindService(connection) }
        bound = false
        carApp = null
        main.postDelayed({
            imageReader.close()
            frameThread.quitSafely()
        }, 500)
        log("stopped")
    }

    private fun requestAppInfo() {
        val app = carApp ?: return
        app.getAppInfo(
            done("getAppInfo") { result ->
                val info = result as? AppInfo
                if (info == null) {
                    log("FAIL: getAppInfo returned ${result?.javaClass?.name}")
                    return@done
                }
                log(
                    "app uses car-app library ${info.libraryDisplayVersion}, " +
                        "API levels ${info.minCarAppApiLevel}..${info.latestCarAppApiLevel}",
                )
                val level = min(CarAppApiLevels.getLatest(), info.latestCarAppApiLevel)
                if (level < info.minCarAppApiLevel) {
                    log("FAIL: no common API level (host ${CarAppApiLevels.getLatest()})")
                    return@done
                }
                handshake(level)
            },
        )
    }

    private fun handshake(level: Int) {
        val app = carApp ?: return
        log("handshake as ${context.packageName} at API level $level")
        app.onHandshakeCompleted(
            Bundleable.create(HandshakeInfo(context.packageName, level)),
            done("onHandshakeCompleted") {
                log("PASS: handshake accepted, the app's HostValidator allows rustauto")
                create()
            },
        )
    }

    private fun create() {
        val app = carApp ?: return
        val intent = Intent(CAR_APP_SERVICE_ACTION).setComponent(target)
        app.onAppCreate(
            carHost,
            intent,
            carConfiguration(),
            done("onAppCreate") {
                log("onAppCreate ok")
                app.onAppStart(
                    done("onAppStart") {
                        log("onAppStart ok")
                        app.onAppResume(
                            done("onAppResume") {
                                log("onAppResume ok")
                                getAppManager()
                            },
                        )
                    },
                )
            },
        )
    }

    private fun getAppManager() {
        val app = carApp ?: return
        app.getManager(
            "app",
            done("getManager(app)") { result ->
                val manager = result as? IAppManager
                if (manager == null) {
                    log("FAIL: getManager(app) returned ${result?.javaClass?.name}")
                    return@done
                }
                appManager = manager
                fetchTemplate()
            },
        )
    }

    private fun fetchTemplate() {
        val manager = appManager ?: return
        manager.getTemplate(
            done("getTemplate") { result ->
                val wrapper = result as? TemplateWrapper
                log("app template: ${wrapper?.template?.javaClass?.simpleName ?: result?.javaClass?.name}")
            },
        )
    }

    private fun onSurfaceCallback(callback: ISurfaceCallback?) {
        surfaceCallback = callback
        if (callback == null) {
            log("app cleared its surface callback")
            return
        }
        log("app registered a surface callback, sending the surface")
        val area = Rect(0, 0, WIDTH, HEIGHT)
        callback.onSurfaceAvailable(Bundleable.create(surfaceContainer()), done("onSurfaceAvailable"))
        callback.onVisibleAreaChanged(area, done("onVisibleAreaChanged"))
        callback.onStableAreaChanged(area, done("onStableAreaChanged"))
    }

    private fun surfaceContainer() = SurfaceContainer(imageReader.surface, WIDTH, HEIGHT, DPI)

    private fun carConfiguration(): Configuration =
        Configuration(context.resources.configuration).apply {
            densityDpi = DPI
            screenWidthDp = WIDTH * 160 / DPI
            screenHeightDp = HEIGHT * 160 / DPI
            smallestScreenWidthDp = min(screenWidthDp, screenHeightDp)
            orientation = Configuration.ORIENTATION_LANDSCAPE
        }

    private fun onImage(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            frames++
            if (frames == 1L) post { log("PASS: first frame drawn by the app") }
            val now = SystemClock.elapsedRealtime()
            if (now - lastPreviewAt < PREVIEW_INTERVAL_MS) return
            lastPreviewAt = now
            val plane = image.planes[0]
            val paddedWidth = plane.rowStride / plane.pixelStride
            val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(plane.buffer)
            val bitmap = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
            val drawn = looksDrawn(bitmap)
            // Save the first frame that has real content, and keep a rolling latest.
            if (drawn && !savedFirst) {
                savedFirst = true
                save(bitmap, "first.png")
            }
            save(bitmap, "latest.png")
            val count = frames
            post { listener.onFrame(bitmap, count, drawn) }
        } catch (e: RuntimeException) {
            post { log("frame read failed: $e") }
        } finally {
            image.close()
        }
    }

    private fun save(bitmap: Bitmap, name: String) {
        val dir = File(context.filesDir, "carhost").apply { mkdirs() }
        runCatching { FileOutputStream(File(dir, name)).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }

    /** True when a 32x18 grid of samples holds more than a handful of colours. */
    private fun looksDrawn(bitmap: Bitmap): Boolean {
        val colours = HashSet<Int>()
        for (y in 0 until 18) {
            for (x in 0 until 32) {
                val px = bitmap.getPixel(x * (bitmap.width - 1) / 31, y * (bitmap.height - 1) / 17)
                colours.add(px and 0xF0F0F0)
            }
        }
        return colours.size > 6
    }

    private fun done(step: String, onOk: (Any?) -> Unit = {}): IOnDoneCallback =
        object : IOnDoneCallback.Stub() {
            override fun getInterfaceVersion(): Int = IOnDoneCallback.VERSION

            override fun onSuccess(response: Bundleable?) = post {
                if (stopped) return@post
                val value = runCatching { response?.get() }
                value.fold(
                    onSuccess = { onOk(it) },
                    onFailure = { log("FAIL: $step reply could not be read: $it") },
                )
            }

            override fun onFailure(failureResponse: Bundleable?) = post {
                val failure = runCatching { failureResponse?.get() as? FailureResponse }.getOrNull()
                val trace = failure?.stackTrace?.lineSequence()?.take(4)?.joinToString("\n    ")
                log("FAIL: $step was rejected by the app:\n    ${trace ?: "no details"}")
            }
        }

    private fun post(block: () -> Unit) {
        main.post(block)
    }

    private fun log(line: String) {
        val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000.0
        val stamped = String.format(java.util.Locale.ROOT, "%6.2fs  %s", seconds, line)
        Log.i(TAG, line)
        listener.onLog(stamped)
    }

    companion object {
        const val TAG = "rustauto-carhost"
        const val CAR_APP_SERVICE_ACTION = "androidx.car.app.CarAppService"
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val DPI = 160
        private const val PREVIEW_INTERVAL_MS = 500L

        /** Car app services installed on this phone, Vela Maps first. */
        fun findCarApps(context: Context): List<ComponentName> {
            val pm = context.packageManager
            val found = pm.queryIntentServices(Intent(CAR_APP_SERVICE_ACTION), 0)
                .mapNotNull { it.serviceInfo }
                .filter { it.exported }
                .map { ComponentName(it.packageName, it.name) }
            return found.sortedBy { if (it.packageName == VELA_PACKAGE) 0 else 1 }
        }

        const val VELA_PACKAGE = "app.vela"
    }
}
