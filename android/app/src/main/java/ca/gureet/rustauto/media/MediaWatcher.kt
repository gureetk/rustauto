package ca.gureet.rustauto.media

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import ca.gureet.rustauto.LogNames
import ca.gureet.rustauto.messages.MessageSettings
import ca.gureet.rustauto.messages.MessagingReader
import ca.gureet.rustauto.messages.NotificationFeed
import kotlin.math.max
import kotlin.math.roundToInt

/** What's playing on the phone, for the car screen's player. */
data class NowPlaying(
    /** The media app's name, such as "Spotify". */
    val appLabel: String,
    /** The media app's package, to open it full screen on the car. */
    val packageName: String,
    val title: String,
    /** Artist, or the app's subtitle. */
    val artist: String,
    val album: String,
    /** Album art, already scaled down to at most [MediaWatcher.ART_MAX_PX]. */
    val art: Bitmap?,
    val position: PlaybackPosition,
) {
    val playing: Boolean get() = position.playing
}

/**
 * rustauto's notification listener, the one the user grants notification
 * access to. Android only lets an app read other apps' media sessions
 * (title, art, play/pause) with that access. Since Milestone 6 it also
 * passes messaging apps' notifications to the car screen
 * ([NotificationFeed]); everything else is ignored. The class keeps its
 * name and package so access granted before Milestone 6 still applies.
 */
class MediaListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        NotificationFeed.connected(this)
    }

    override fun onListenerDisconnected() {
        NotificationFeed.disconnected(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?, rankingMap: RankingMap?) {
        if (sbn == null || sbn.packageName == packageName) return
        val messaging = MessagingReader.isMessaging(sbn, packageName)
        // An app can post messages without MessagingStyle, which rustauto can't show.
        val message = messaging || sbn.notification.category == Notification.CATEGORY_MESSAGE
        if (message && NotificationFeed.watching && sbn.notification.flags and Notification.FLAG_ONGOING_EVENT == 0) {
            // What messaging apps post during a session, to see why a message didn't show. No message text, and
            // nothing about other apps' notifications.
            Log.i("rustauto", "messages: notification from ${LogNames.app(sbn.packageName)}: ${MessagingReader.describe(sbn)}")
        }
        if (!messaging) return
        MessageSettings.rememberApp(this, sbn.packageName)
        NotificationFeed.posted(sbn, rankingMap)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?, rankingMap: RankingMap?) {
        if (sbn != null) NotificationFeed.removed(sbn)
    }
}

/** Notification access, which [MediaWatcher] needs. */
object MediaAccess {
    fun component(context: Context): ComponentName = ComponentName(context, MediaListenerService::class.java)

    fun granted(context: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    /** Opens the system screen where the user allows it. */
    fun settingsIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component(context).flattenToString())
        } else {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        }
}

/**
 * Follows the phone's active media session (the one playing, else the most
 * recent) and reports what it plays to [onChange] on the main thread, with
 * null when there is none or rustauto has no notification access. Also sends
 * it Previous, Play/Pause and Next.
 *
 * Main thread only.
 */
class MediaWatcher(
    private val context: Context,
    private val onChange: (NowPlaying?) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val sessions = context.getSystemService(MediaSessionManager::class.java)
    private var controller: MediaController? = null

    /**
     * [controller]'s track details, as last reported. Reading them from the
     * session copies the album art across each time, as a new bitmap, so
     * that's only done once per session.
     */
    private var metadata: MediaMetadata? = null
    private var started = false
    private var artSource: Bitmap? = null
    private var artScaled: Bitmap? = null

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        choose(list.orEmpty())
    }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            this@MediaWatcher.metadata = metadata
            publish()
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            // Another app may have started playing; prefer it.
            if (state?.state != PlaybackState.STATE_PLAYING) refresh() else publish()
        }

        override fun onSessionDestroyed() = refresh()
    }

    /** Starts watching. Returns false without notification access. */
    fun start(): Boolean {
        if (started) return true
        if (!MediaAccess.granted(context)) {
            Log.i(TAG, "no notification access; the car screen's player stays empty")
            onChange(null)
            return false
        }
        return try {
            sessions?.addOnActiveSessionsChangedListener(sessionsListener, MediaAccess.component(context), main)
            started = true
            refresh()
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "media sessions not readable", e)
            onChange(null)
            false
        }
    }

    fun stop() {
        if (!started) return
        started = false
        sessions?.removeOnActiveSessionsChangedListener(sessionsListener)
        controller?.unregisterCallback(callback)
        controller = null
        metadata = null
    }

    /** Pauses if playing, plays otherwise. */
    fun playPause() {
        val c = controller ?: return
        when (c.playbackState?.state) {
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING -> c.transportControls.pause()
            else -> c.transportControls.play()
        }
    }

    fun play() {
        controller?.transportControls?.play()
    }

    fun pause() {
        controller?.transportControls?.pause()
    }

    fun next() {
        controller?.transportControls?.skipToNext()
    }

    /** Back a track, or to the start of this one; the app decides, as on its own screen. */
    fun previous() {
        controller?.transportControls?.skipToPrevious()
    }

    private fun refresh() {
        if (!started) return
        val list = try {
            sessions?.getActiveSessions(MediaAccess.component(context)).orEmpty()
        } catch (e: SecurityException) {
            Log.w(TAG, "media sessions not readable", e)
            emptyList()
        }
        choose(list)
    }

    private fun choose(list: List<MediaController>) {
        if (!started) return
        // The list is newest first; a playing session beats a paused one.
        val chosen = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
        val current = controller
        if (chosen?.sessionToken != current?.sessionToken) {
            current?.unregisterCallback(callback)
            controller = chosen
            chosen?.registerCallback(callback, main)
            metadata = chosen?.metadata
            Log.i(TAG, "media session: ${chosen?.let { LogNames.app(it.packageName) } ?: "none"}")
        }
        publish()
    }

    private fun publish() {
        onChange(controller?.let { snapshot(it) })
    }

    private fun snapshot(c: MediaController): NowPlaying {
        val meta = metadata
        val state = c.playbackState
        fun text(vararg keys: String): String =
            keys.firstNotNullOfOrNull { key -> meta?.getString(key)?.takeIf { it.isNotBlank() } }.orEmpty()
        val playing = state?.state == PlaybackState.STATE_PLAYING
        val position = PlaybackPosition(
            positionMs = state?.position?.coerceAtLeast(0) ?: 0L,
            updatedAtMs = state?.lastPositionUpdateTime?.takeIf { it > 0 } ?: SystemClock.elapsedRealtime(),
            speed = state?.playbackSpeed?.takeIf { it > 0f } ?: 1f,
            playing = playing,
            durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0) ?: 0L,
        )
        return NowPlaying(
            appLabel = appLabel(c.packageName),
            packageName = c.packageName,
            title = text(MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
            artist = text(
                MediaMetadata.METADATA_KEY_ARTIST,
                MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
            ),
            album = text(MediaMetadata.METADATA_KEY_ALBUM),
            art = art(meta),
            position = position,
        )
    }

    /** The session's art scaled down once, so the car screen never draws a huge bitmap. */
    private fun art(meta: MediaMetadata?): Bitmap? {
        val source = meta?.let {
            it.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: it.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: it.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        }
        if (source === artSource) return artScaled
        artSource = source
        artScaled = source?.let { scaled(it) }
        return artScaled
    }

    private fun scaled(bitmap: Bitmap): Bitmap? = try {
        val longest = max(bitmap.width, bitmap.height)
        if (longest <= ART_MAX_PX) {
            bitmap
        } else {
            val ratio = ART_MAX_PX.toFloat() / longest
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).roundToInt().coerceAtLeast(1),
                (bitmap.height * ratio).roundToInt().coerceAtLeast(1),
                true,
            )
        }
    } catch (e: RuntimeException) {
        Log.w(TAG, "album art unusable", e)
        null
    }

    private fun appLabel(packageName: String): String = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        packageName
    }

    companion object {
        private const val TAG = "rustauto"
        const val ART_MAX_PX = 320
    }
}
