package ca.gureet.rustauto.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import ca.gureet.rustauto.carhost.CarAppInfo
import ca.gureet.rustauto.carhost.CarApps
import ca.gureet.rustauto.media.MediaApp
import ca.gureet.rustauto.media.MediaApps

/**
 * The phone's car apps and media apps, for the launcher and the media
 * screen. Reading them asks the package manager about every app, which is
 * too slow for the main thread while the car screen is drawn. So they are
 * read on a background thread once when the session starts, and again when an
 * app is installed, updated, removed, or turned on or off.
 *
 * Main thread only. [onChanged] runs after each read.
 */
class InstalledApps(private val context: Context, private val onChanged: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var reading = false
    private var readAgain = false
    private var stopped = false

    var carApps: List<CarAppInfo> = emptyList()
        private set
    var mediaApps: List<MediaApp> = emptyList()
        private set

    /** The apps have been read at least once; until then the lists are empty because nobody looked. */
    var loaded = false
        private set

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) = read()
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        // Android itself sends these, which reaches a receiver that isn't exported.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        read()
    }

    fun stop() {
        if (stopped) return
        stopped = true
        try {
            context.unregisterReceiver(receiver)
        } catch (e: IllegalArgumentException) {
            // Never started.
        }
    }

    private fun read() {
        if (stopped) return
        if (reading) {
            // Something changed since this read began.
            readAgain = true
            return
        }
        reading = true
        val appContext = context.applicationContext
        Thread({
            val found = try {
                CarApps.installed(appContext) to MediaApps.find(appContext)
            } catch (e: RuntimeException) {
                Log.w(TAG, "apps: couldn't read the installed apps", e)
                null
            }
            main.post { onRead(found) }
        }, "rustauto-apps").start()
    }

    private fun onRead(found: Pair<List<CarAppInfo>, List<MediaApp>>?) {
        reading = false
        if (stopped) return
        // A failed read keeps the last lists.
        found?.let { (car, media) ->
            carApps = car
            mediaApps = media
        }
        loaded = true
        Log.i(TAG, "apps: ${carApps.size} car apps, ${mediaApps.size} media apps")
        onChanged()
        if (readAgain) {
            readAgain = false
            read()
        }
    }

    private companion object {
        const val TAG = "rustauto"
    }
}
