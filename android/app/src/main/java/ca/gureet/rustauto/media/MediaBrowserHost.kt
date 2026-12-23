package ca.gureet.rustauto.media

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.util.Log
import android.view.KeyEvent
import ca.gureet.rustauto.LogNames
import ca.gureet.rustauto.mediascreen.ArtKey
import ca.gureet.rustauto.mediascreen.BrowseItem
import ca.gureet.rustauto.mediascreen.Connection
import ca.gureet.rustauto.mediascreen.ContentStyle
import ca.gureet.rustauto.mediascreen.CustomControl
import ca.gureet.rustauto.mediascreen.ItemStyle
import ca.gureet.rustauto.mediascreen.NodeContent
import ca.gureet.rustauto.mediascreen.PlaybackInfo
import ca.gureet.rustauto.mediascreen.QueueEntry

/**
 * rustauto's connection to one media app, the way Android Auto connects: a
 * `MediaBrowserCompat` to the app's `MediaBrowserService` (or Media3
 * `MediaLibraryService`) with Android Auto's root hints, its browse tree
 * loaded folder by folder, search, and a `MediaController` on the session
 * the browser hands back, for Now Playing and the controls. The compat
 * browser is needed for search, which the platform's `MediaBrowser` lacks;
 * it talks to compat and Media3 services over their extra binder.
 *
 * Apps decide in `onGetRoot` who may browse them. Many allow anyone; apps
 * built on Google's sample validator allow apps with notification access,
 * which rustauto has for its player; some only allow Android Auto and their
 * own list. A refusal shows as [Connection.REFUSED], and an app that lets
 * rustauto in with an empty tree (the sample's answer to callers it doesn't
 * know) as [Connection.EMPTY]. Either way, if the app has an active session
 * that rustauto can see through notification access, Now Playing and the
 * controls still work.
 *
 * Main thread only. [listener] hears about every change.
 */
class MediaBrowserHost(
    private val context: Context,
    val app: MediaApp,
    private val art: MediaArt,
    private val listener: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var link: Link? = null
    private var controller: MediaController? = null

    /**
     * The session's track details, as last reported. Reading them from
     * [controller] copies the picture across from the app each time, so
     * that's only done once; after that, callbacks bring the changes. The
     * same goes for [queue].
     */
    private var metadata: MediaMetadata? = null
    private val subscribed = HashSet<String>()
    private val styles = HashMap<String, ContentStyle>()
    private var searchToken = 0
    private var released = false

    var connection = Connection.NONE
        private set
    var root: String? = null
        private set

    /** The styles the root's extras set for the whole tree. */
    var rootStyle = ContentStyle.DEFAULT
        private set
    var searchSupported = false
        private set

    /** Children of each loaded folder, by its media id. */
    val children = HashMap<String, NodeContent>()
    var searchResults: NodeContent? = null
        private set
    var playback: PlaybackInfo? = null
        private set
    var queue: List<QueueEntry> = emptyList()
        private set
    var queueTitle: String? = null
        private set

    private val connectTimeout = Runnable {
        if (connection == Connection.CONNECTING) {
            Log.w(TAG, "media ${LogNames.app(app.packageName)}: no answer in ${CONNECT_TIMEOUT_MS / 1000} s")
            connection = Connection.FAILED
            disconnect()
            findSession()
            listener()
        }
    }

    /**
     * One connection to the app, with callbacks of its own. A callback that
     * belongs to an earlier connection is ignored: it would read [browser]
     * while the new one is still connecting, which throws.
     */
    private inner class Link(hints: Bundle) : MediaBrowserCompat.ConnectionCallback() {
        val browser = MediaBrowserCompat(context, app.component, this, hints)
        val subscription = ChildrenCallback(this)

        val current: Boolean get() = !released && link === this

        override fun onConnected() {
            if (!current) return
            main.removeCallbacks(connectTimeout)
            val rootId = browser.root
            val extras = browser.extras
            rootStyle = ContentStyle.DEFAULT.overriddenBy(
                extras?.getInt(KEY_BROWSABLE_HINT, 0) ?: 0,
                extras?.getInt(KEY_PLAYABLE_HINT, 0) ?: 0,
            )
            searchSupported = extras?.getBoolean(KEY_SEARCH_SUPPORTED, false) == true
            root = rootId
            connection = Connection.CONNECTED
            Log.i(
                TAG,
                "media ${LogNames.app(app.packageName)}: connected" +
                    (if (searchSupported) ", search" else "") +
                    ", styles ${rootStyle.browsable.name.lowercase()}/${rootStyle.playable.name.lowercase()}",
            )
            useController(controllerFor(browser))
            load(rootId)
            listener()
        }

        override fun onConnectionFailed() {
            if (!current) return
            main.removeCallbacks(connectTimeout)
            Log.i(TAG, "media ${LogNames.app(app.packageName)}: refused rustauto (it only lets some apps browse it)")
            connection = Connection.REFUSED
            link = null
            findSession()
            listener()
        }

        override fun onConnectionSuspended() {
            if (!current) return
            Log.w(TAG, "media ${LogNames.app(app.packageName)}: service went away")
            connection = Connection.FAILED
            // Android would reconnect this one by itself; Try again makes a new one.
            disconnect()
            subscribed.clear()
            useController(null)
            listener()
        }
    }

    private inner class ChildrenCallback(private val link: Link) : MediaBrowserCompat.SubscriptionCallback() {
        override fun onChildrenLoaded(parentId: String, items: List<MediaBrowserCompat.MediaItem>) {
            if (!link.current) return
            val style = styles[parentId] ?: rootStyle
            val converted = items.mapNotNull { toItem(it, style) }
            children[parentId] = NodeContent.Loaded(converted)
            if (parentId == root && converted.isEmpty() && connection == Connection.CONNECTED) {
                // Google's sample validator lets unknown callers in with an empty root.
                Log.i(TAG, "media ${LogNames.app(app.packageName)}: connected but its tree is empty")
                connection = Connection.EMPTY
            } else if (parentId == root && connection == Connection.EMPTY && converted.isNotEmpty()) {
                connection = Connection.CONNECTED
            }
            Log.i(TAG, "media ${LogNames.app(app.packageName)}: ${converted.size} items")
            listener()
        }

        override fun onError(parentId: String) {
            if (!link.current) return
            Log.w(TAG, "media ${LogNames.app(app.packageName)}: couldn't load a folder")
            children[parentId] = NodeContent.Failed("${app.label} couldn't load this")
            listener()
        }
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            this@MediaBrowserHost.metadata = metadata
            refreshPlayback()
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) = refreshPlayback()

        override fun onQueueChanged(items: MutableList<MediaSession.QueueItem>?) {
            queue = entries(items)
            refreshPlayback()
        }

        override fun onQueueTitleChanged(title: CharSequence?) {
            queueTitle = title?.toString()
            refreshPlayback()
        }

        override fun onExtrasChanged(extras: Bundle?) = refreshPlayback()

        override fun onSessionDestroyed() {
            useController(null)
            listener()
        }
    }

    /** Connects to the app's service with Android Auto's root hints. */
    fun connect() {
        if (released) return
        disconnect()
        subscribed.clear()
        children.clear()
        styles.clear()
        clearSearch()
        connection = Connection.CONNECTING
        val hints = Bundle().apply {
            putBoolean(KEY_CONTENT_STYLE_SUPPORTED, true)
            putInt(KEY_ROOT_CHILDREN_LIMIT, MAX_TABS)
            putInt(KEY_ROOT_CHILDREN_SUPPORTED_FLAGS, MediaBrowser.MediaItem.FLAG_BROWSABLE)
            putInt(KEY_MEDIA_ART_SIZE, MediaArt.LARGE_PX)
        }
        Log.i(TAG, "media ${LogNames.app(app.packageName)}: connecting")
        val created = Link(hints)
        link = created
        main.removeCallbacks(connectTimeout)
        main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
        try {
            created.browser.connect()
        } catch (e: RuntimeException) {
            Log.w(TAG, "media ${LogNames.app(app.packageName)}: couldn't bind", e)
            main.removeCallbacks(connectTimeout)
            connection = Connection.FAILED
            link = null
        }
        listener()
    }

    /** Loads (and follows) the children of [parentId]. */
    fun load(parentId: String) {
        val from = link ?: return
        val b = from.browser
        if (!b.isConnected) return
        if (parentId in subscribed && children[parentId] !is NodeContent.Failed) return
        if (children[parentId] !is NodeContent.Loaded) children[parentId] = NodeContent.Loading
        subscribed += parentId
        try {
            b.subscribe(parentId, from.subscription)
        } catch (e: RuntimeException) {
            Log.w(TAG, "media ${LogNames.app(app.packageName)}: subscribe failed", e)
            children[parentId] = NodeContent.Failed("${app.label} couldn't load this")
        }
        // An app that never answers shouldn't leave a spinner forever.
        main.postDelayed({
            if (from.current && children[parentId] == NodeContent.Loading) {
                children[parentId] = NodeContent.Failed("${app.label} didn't answer")
                subscribed -= parentId
                listener()
            }
        }, LOAD_TIMEOUT_MS)
    }

    /** Stops following [parentId], for a folder the driver left. */
    fun unload(parentId: String) {
        if (parentId == root || !subscribed.remove(parentId)) return
        try {
            link?.browser?.unsubscribe(parentId)
        } catch (e: RuntimeException) {
            Log.w(TAG, "media ${LogNames.app(app.packageName)}: unsubscribe failed", e)
        }
        children.remove(parentId)
    }

    /** Asks the app to search for [query]; results arrive in [searchResults]. */
    fun search(query: String) {
        val b = link?.browser ?: return
        val token = ++searchToken
        searchResults = NodeContent.Loading
        try {
            b.search(query, Bundle(), object : MediaBrowserCompat.SearchCallback() {
                override fun onSearchResult(query: String, extras: Bundle?, items: List<MediaBrowserCompat.MediaItem>) {
                    if (released || token != searchToken) return
                    searchResults = NodeContent.Loaded(items.mapNotNull { toItem(it, rootStyle) })
                    Log.i(TAG, "media ${LogNames.app(app.packageName)}: ${items.size} search results")
                    listener()
                }

                override fun onError(query: String, extras: Bundle?) {
                    if (released || token != searchToken) return
                    searchResults = NodeContent.Failed("${app.label} couldn't search")
                    listener()
                }
            })
        } catch (e: RuntimeException) {
            Log.w(TAG, "media ${LogNames.app(app.packageName)}: search failed", e)
            searchResults = NodeContent.Failed("${app.label} couldn't search")
        }
        listener()
    }

    fun clearSearch() {
        searchToken++
        searchResults = null
    }

    /** Plays [item] (`playFromMediaId`), as Android Auto does when it's tapped. */
    fun play(item: BrowseItem) {
        val c = controller
        if (c == null) {
            Log.w(TAG, "media ${LogNames.app(app.packageName)}: no session to play an item")
            return
        }
        c.transportControls.playFromMediaId(item.id, Bundle())
    }

    fun playPause() {
        val c = controller
        if (c == null) {
            sendMediaButton(KeyEvent.KEYCODE_MEDIA_PLAY)
            return
        }
        when (c.playbackState?.state) {
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> c.transportControls.pause()
            else -> c.transportControls.play()
        }
    }

    fun next() {
        controller?.transportControls?.skipToNext()
    }

    fun previous() {
        controller?.transportControls?.skipToPrevious()
    }

    fun seekTo(fraction: Float) {
        val c = controller ?: return
        val duration = playback?.position?.durationMs ?: return
        if (duration <= 0) return
        c.transportControls.seekTo((duration * fraction).toLong())
    }

    fun custom(action: String) {
        val c = controller ?: return
        val extras = c.playbackState?.customActions?.firstOrNull { it.action == action }?.extras ?: Bundle()
        c.transportControls.sendCustomAction(action, extras)
    }

    fun skipToQueueItem(id: Long) {
        controller?.transportControls?.skipToQueueItem(id)
    }

    /**
     * Starts the app without browsing it: a Play media button sent to its
     * media button receiver, which is how a headset starts most music apps.
     */
    fun start() {
        val c = controller
        if (c != null) {
            c.transportControls.play()
            return
        }
        sendMediaButton(KeyEvent.KEYCODE_MEDIA_PLAY)
        // Its session shows up once it starts.
        main.postDelayed({ if (!released && findSession()) listener() }, SESSION_WAIT_MS)
    }

    /** Runs the app's fix for its playback error, such as signing in; it opens on the phone. */
    fun fixError() {
        val intent = controller?.playbackState?.extras?.let { extras ->
            @Suppress("DEPRECATION")
            extras.getParcelable<PendingIntent>(KEY_ERROR_RESOLUTION_INTENT)
        } ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION") // Its replacements need API 36; this one still works there.
                val options = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                intent.send(context, 0, null, null, null, null, options.toBundle())
            } else {
                intent.send()
            }
        } catch (e: Exception) {
            Log.w(TAG, "media ${LogNames.app(app.packageName)}: couldn't run its error fix", e)
        }
    }

    /**
     * Without a browser session (refused, or not answering), uses the app's
     * active session if rustauto can see it through notification access.
     * Returns whether one was found. Call once a second or so.
     */
    fun findSession(): Boolean {
        if (released || controller != null || connection == Connection.CONNECTED || connection == Connection.CONNECTING) return false
        if (!MediaAccess.granted(context)) return false
        val sessions = try {
            context.getSystemService(MediaSessionManager::class.java)
                ?.getActiveSessions(MediaAccess.component(context))
                .orEmpty()
        } catch (e: SecurityException) {
            return false
        }
        val found = sessions.firstOrNull { it.packageName == app.packageName } ?: return false
        Log.i(TAG, "media ${LogNames.app(app.packageName)}: following its active session")
        useController(found)
        return true
    }

    fun release() {
        released = true
        main.removeCallbacksAndMessages(null)
        useController(null)
        disconnect()
    }

    /** Closes the connection to the app, if there is one, and stops listening to it. */
    private fun disconnect() {
        val old = link ?: return
        link = null
        try {
            old.browser.disconnect()
        } catch (e: RuntimeException) {
            Log.w(TAG, "media ${LogNames.app(app.packageName)}: disconnect failed", e)
        }
    }

    private fun useController(next: MediaController?) {
        controller?.unregisterCallback(controllerCallback)
        controller = next
        next?.registerCallback(controllerCallback, main)
        metadata = next?.metadata
        queue = entries(next?.queue)
        queueTitle = next?.queueTitle?.toString()
        refreshPlayback(notify = false)
    }

    /** Before the queue is shown: reads it again if the art cache has dropped pictures that came with it. */
    fun restoreQueueArt() {
        val c = controller ?: return
        if (queue.any { entry -> entry.art?.let { art.dropped(it) } == true }) queue = entries(c.queue)
    }

    private fun entries(items: List<MediaSession.QueueItem>?): List<QueueEntry> = items.orEmpty().mapNotNull { q ->
        val d = MediaDescriptionCompat.fromMediaDescription(q.description) ?: return@mapNotNull null
        QueueEntry(q.queueId, d.title?.toString().orEmpty(), subtitle(d), art(d, "queue/${q.queueId}"))
    }

    private fun refreshPlayback(notify: Boolean = true) {
        playback = controller?.let { snapshot(it) }
        if (notify && !released) listener()
    }

    private fun snapshot(c: MediaController): PlaybackInfo {
        val meta = metadata
        val state = c.playbackState
        fun text(vararg keys: String): String =
            keys.firstNotNullOfOrNull { key -> meta?.getString(key)?.takeIf { it.isNotBlank() } }.orEmpty()
        val actions = state?.actions ?: 0L
        val known = state != null && actions != 0L
        val position = PlaybackPosition(
            positionMs = state?.position?.coerceAtLeast(0) ?: 0L,
            updatedAtMs = state?.lastPositionUpdateTime?.takeIf { it > 0 } ?: SystemClock.elapsedRealtime(),
            speed = state?.playbackSpeed?.takeIf { it > 0f } ?: 1f,
            playing = state?.state == PlaybackState.STATE_PLAYING,
            durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0) ?: 0L,
        )
        val sessionExtras = try {
            c.extras
        } catch (e: RuntimeException) {
            null
        }
        val stateExtras = state?.extras
        val error = if (state?.state == PlaybackState.STATE_ERROR) {
            state.errorMessage?.toString()?.takeIf { it.isNotBlank() } ?: "${app.label} can't play right now"
        } else {
            null
        }
        val custom = state?.customActions.orEmpty().map { action ->
            CustomControl(
                action = action.action,
                name = action.name?.toString().orEmpty(),
                icon = action.icon.takeIf { it != 0 }?.let { MediaArt.resource(c.packageName, it) },
            )
        }
        val subtitle = text(
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
            MediaMetadata.METADATA_KEY_ARTIST,
            MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
        )
        return PlaybackInfo(
            title = text(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE),
            subtitle = subtitle,
            // Some apps put the album in the subtitle already.
            album = text(MediaMetadata.METADATA_KEY_ALBUM).takeIf { it != subtitle }.orEmpty(),
            art = nowPlayingArt(meta),
            position = position,
            buffering = state?.state == PlaybackState.STATE_BUFFERING || state?.state == PlaybackState.STATE_CONNECTING,
            canPrevious = !known || actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
            canNext = !known || actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
            canSeek = actions and PlaybackState.ACTION_SEEK_TO != 0L,
            reservePrevious = sessionExtras?.getBoolean(KEY_RESERVE_PREVIOUS, false) == true,
            reserveNext = sessionExtras?.getBoolean(KEY_RESERVE_NEXT, false) == true,
            custom = custom,
            error = error,
            errorAction = if (error != null) stateExtras?.getString(KEY_ERROR_RESOLUTION_LABEL) else null,
            mediaId = meta?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) ?: stateExtras?.getString(KEY_STATE_MEDIA_ID),
            activeQueueId = state?.activeQueueItemId?.takeIf { it != MediaSession.QueueItem.UNKNOWN_ID.toLong() },
        )
    }

    private fun nowPlayingArt(meta: MediaMetadata?): ArtKey? {
        if (meta == null) return null
        val bitmap = meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (bitmap != null) return art.put("${app.packageName}/now-playing", bitmap, large = true)
        val uri = listOf(
            MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
            MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
        ).firstNotNullOfOrNull { meta.getString(it)?.takeIf { value -> value.isNotBlank() } }
        return uri?.let { MediaArt.uri(it, app.packageName, large = true) }
    }

    /** The platform controller for the session the browser hands back. */
    private fun controllerFor(b: MediaBrowserCompat): MediaController? = try {
        (b.sessionToken.token as? MediaSession.Token)?.let { MediaController(context, it) }
    } catch (e: RuntimeException) {
        Log.w(TAG, "media ${LogNames.app(app.packageName)}: no usable session token", e)
        null
    }

    /** One `MediaItem` as the screen draws it, styled by its parent's [style]. */
    private fun toItem(item: MediaBrowserCompat.MediaItem, style: ContentStyle): BrowseItem? {
        val d = item.description
        val id = item.mediaId ?: return null
        val extras = d.extras
        val childStyle = style.overriddenBy(
            extras?.getInt(KEY_BROWSABLE_HINT, 0) ?: 0,
            extras?.getInt(KEY_PLAYABLE_HINT, 0) ?: 0,
        )
        if (item.isBrowsable) styles[id] = childStyle
        val single = ItemStyle.fromHint(extras?.getInt(KEY_SINGLE_ITEM_HINT, 0) ?: 0)
        val completion = extras?.getInt(KEY_COMPLETION_STATUS, -1) ?: -1
        val percentage = extras?.getDouble(KEY_COMPLETION_PERCENTAGE, -1.0) ?: -1.0
        return BrowseItem(
            id = id,
            title = d.title?.toString().orEmpty(),
            subtitle = subtitle(d),
            browsable = item.isBrowsable,
            playable = item.isPlayable,
            art = art(d, id),
            style = style.forItem(item.isBrowsable, single),
            group = extras?.getString(KEY_GROUP_TITLE)?.takeIf { it.isNotBlank() },
            explicit = extras?.getLong(KEY_IS_EXPLICIT, 0L) == 1L,
            downloaded = extras?.getLong(KEY_DOWNLOAD_STATUS, 0L) == STATUS_DOWNLOADED,
            progress = when {
                percentage in 0.0..1.0 -> percentage.toFloat()
                completion == COMPLETION_PARTIAL -> 0.5f
                else -> null
            },
            played = completion == COMPLETION_FULL,
            childStyle = childStyle,
        )
    }

    private fun subtitle(d: MediaDescriptionCompat): String =
        d.subtitle?.toString()?.takeIf { it.isNotBlank() } ?: d.description?.toString().orEmpty()

    private fun art(d: MediaDescriptionCompat, name: String): ArtKey? {
        d.iconBitmap?.let { return art.put("${app.packageName}/$name", it) }
        return d.iconUri?.toString()?.takeIf { it.isNotBlank() }?.let { MediaArt.uri(it, app.packageName) }
    }

    /** Sends a media key to the app's media button receiver, pressed and released. */
    private fun sendMediaButton(keyCode: Int) {
        Log.i(TAG, "media ${LogNames.app(app.packageName)}: sending media button $keyCode")
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val intent = Intent(Intent.ACTION_MEDIA_BUTTON)
                .setPackage(app.packageName)
                .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, keyCode))
            try {
                context.sendBroadcast(intent)
            } catch (e: RuntimeException) {
                Log.w(TAG, "media ${LogNames.app(app.packageName)}: media button failed", e)
            }
        }
    }

    companion object {
        private const val TAG = "rustauto"
        const val MAX_TABS = 4
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val LOAD_TIMEOUT_MS = 15_000L
        private const val SESSION_WAIT_MS = 1_500L

        // Root hints Android Auto sends (androidx.media.utils.MediaConstants).
        const val KEY_CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        const val KEY_ROOT_CHILDREN_LIMIT = "androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_LIMIT"
        const val KEY_ROOT_CHILDREN_SUPPORTED_FLAGS = "androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_SUPPORTED_FLAGS"
        const val KEY_MEDIA_ART_SIZE = "android.media.extras.MEDIA_ART_SIZE_HINT_PIXELS"

        // Root extras and item extras.
        const val KEY_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        const val KEY_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        const val KEY_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        const val KEY_SINGLE_ITEM_HINT = "android.media.browse.CONTENT_STYLE_SINGLE_ITEM_HINT"
        const val KEY_GROUP_TITLE = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
        const val KEY_IS_EXPLICIT = "android.media.IS_EXPLICIT"
        const val KEY_DOWNLOAD_STATUS = "android.media.extra.DOWNLOAD_STATUS"
        const val STATUS_DOWNLOADED = 2L
        const val KEY_COMPLETION_STATUS = "android.media.extra.PLAYBACK_STATUS"
        const val COMPLETION_PARTIAL = 1
        const val COMPLETION_FULL = 2
        const val KEY_COMPLETION_PERCENTAGE = "androidx.media.MediaItem.Extras.COMPLETION_PERCENTAGE"

        // Session and playback state extras.
        const val KEY_RESERVE_PREVIOUS = "android.media.playback.ALWAYS_RESERVE_SPACE_FOR.ACTION_SKIP_TO_PREVIOUS"
        const val KEY_RESERVE_NEXT = "android.media.playback.ALWAYS_RESERVE_SPACE_FOR.ACTION_SKIP_TO_NEXT"
        const val KEY_STATE_MEDIA_ID = "androidx.media.PlaybackStateCompat.Extras.KEY_MEDIA_ID"
        const val KEY_ERROR_RESOLUTION_LABEL = "android.media.extras.ERROR_RESOLUTION_ACTION_LABEL"
        const val KEY_ERROR_RESOLUTION_INTENT = "android.media.extras.ERROR_RESOLUTION_ACTION_INTENT"
    }
}
