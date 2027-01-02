package ca.gureet.rustauto.media

import android.content.Context
import android.media.browse.MediaBrowser
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import ca.gureet.rustauto.LogNames

/**
 * Checks, on the phone, whether each media app lets rustauto browse it:
 * connects the way the car screen does, asks for the root's children, and
 * reports what happened. Used by the car screen settings, so the driver can
 * see which apps will work before getting in the car.
 *
 * Main thread only.
 */
class MediaAppCheck(private val context: Context) {
    enum class Outcome {
        /** Connected and the app shared its browse tree. */
        WORKS,

        /** Connected, but the tree is empty: the app hides it from callers it doesn't know. */
        EMPTY,

        /** The app turned rustauto down. */
        REFUSED,

        /** No answer in time. */
        NO_ANSWER,
    }

    data class Result(
        val app: MediaApp,
        val outcome: Outcome,
        /** Items at the root. */
        val items: Int = 0,
        /** Folders at the root that would show as tabs. */
        val tabs: Int = 0,
        val search: Boolean = false,
    ) {
        /** One line for logcat. */
        fun describe(): String = "${LogNames.app(app.packageName)}: ${outcome.name.lowercase()}" +
            (if (outcome == Outcome.WORKS) ", $items items at the root" + (if (tabs > 0) " ($tabs tabs)" else "") else "") +
            (if (search) ", search" else "")
    }

    private val main = Handler(Looper.getMainLooper())
    private var cancelled = false

    /** Checks [apps] one at a time, reporting each to [onResult], then calls [onDone]. */
    fun run(apps: List<MediaApp>, onResult: (Result) -> Unit, onDone: () -> Unit) {
        cancelled = false
        fun next(index: Int) {
            if (cancelled) return
            val app = apps.getOrNull(index)
            if (app == null) {
                onDone()
                return
            }
            check(app) { result ->
                Log.i(TAG, "media app check: ${result.describe()}")
                if (cancelled) return@check
                onResult(result)
                next(index + 1)
            }
        }
        next(0)
    }

    fun cancel() {
        cancelled = true
    }

    private fun check(app: MediaApp, done: (Result) -> Unit) {
        var finished = false
        var browser: MediaBrowser? = null
        var search = false
        fun finish(result: Result) {
            if (finished) return
            finished = true
            main.removeCallbacksAndMessages(app)
            try {
                browser?.disconnect()
            } catch (e: RuntimeException) {
                Log.w(TAG, "media app check: disconnect failed", e)
            }
            done(result)
        }
        val callback = object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() {
                val b = browser ?: return
                search = b.extras?.getBoolean(MediaBrowserHost.KEY_SEARCH_SUPPORTED, false) == true
                try {
                    b.subscribe(b.root, object : MediaBrowser.SubscriptionCallback() {
                        override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>) {
                            val tabs = if (children.size in 2..MediaBrowserHost.MAX_TABS && children.all { it.isBrowsable }) children.size else 0
                            val outcome = if (children.isEmpty()) Outcome.EMPTY else Outcome.WORKS
                            finish(Result(app, outcome, children.size, tabs, search))
                        }

                        override fun onError(parentId: String) {
                            finish(Result(app, Outcome.EMPTY, search = search))
                        }
                    })
                } catch (e: RuntimeException) {
                    finish(Result(app, Outcome.EMPTY, search = search))
                }
            }

            override fun onConnectionFailed() = finish(Result(app, Outcome.REFUSED))

            override fun onConnectionSuspended() = finish(Result(app, Outcome.NO_ANSWER))
        }
        val hints = Bundle().apply {
            putBoolean(MediaBrowserHost.KEY_CONTENT_STYLE_SUPPORTED, true)
            putInt(MediaBrowserHost.KEY_ROOT_CHILDREN_LIMIT, MediaBrowserHost.MAX_TABS)
            putInt(MediaBrowserHost.KEY_ROOT_CHILDREN_SUPPORTED_FLAGS, MediaBrowser.MediaItem.FLAG_BROWSABLE)
        }
        main.postAtTime({ finish(Result(app, Outcome.NO_ANSWER)) }, app, android.os.SystemClock.uptimeMillis() + TIMEOUT_MS)
        try {
            browser = MediaBrowser(context, app.component, callback, hints).also { it.connect() }
        } catch (e: RuntimeException) {
            Log.w(TAG, "media app check: couldn't bind ${LogNames.app(app.packageName)}", e)
            finish(Result(app, Outcome.REFUSED))
        }
    }

    private companion object {
        const val TAG = "rustauto"
        const val TIMEOUT_MS = 10_000L
    }
}
