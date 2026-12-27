package ca.gureet.rustauto.mediascreen

import android.content.Context
import android.os.SystemClock
import android.util.Log
import ca.gureet.rustauto.LogNames
import ca.gureet.rustauto.carhost.CarProfiles
import ca.gureet.rustauto.carhost.HostSettings
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.dashboard.TouchMapping
import ca.gureet.rustauto.launcher.InstalledApps
import ca.gureet.rustauto.media.MediaApp
import ca.gureet.rustauto.media.MediaArt
import ca.gureet.rustauto.media.MediaBrowserHost
import ca.gureet.rustauto.projection.SceneCard
import ca.gureet.rustauto.template.Key
import ca.gureet.rustauto.template.Keyboard
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.Frames
import ca.gureet.rustauto.theme.ListTouch

/**
 * The full-screen media app on the car screen, like Android Auto's: rustauto
 * connects to a media app's browser service ([MediaBrowserHost]) and draws
 * its Now Playing view, browse tree, search and queue itself
 * ([MediaLayout], [MediaPainter]), with an app switcher when the phone has
 * more than one media app.
 *
 * The scene opens it from the rail's music button and closes it from the
 * rail; the connection stays up while it's closed, so it opens where the
 * driver left it.
 *
 * Main thread only.
 */
class MediaScreen(
    private val context: Context,
    private val painter: MediaPainter,
    private val installed: InstalledApps,
) : SceneCard {
    private val art = MediaArt(context) { artVersion++; render() }
    private val touch = ListTouch<MediaTarget>(Frames.OnMain(), maxScroll = { layout?.maxScroll }, onScroll = { relayout() })
    private var apps: List<MediaApp> = emptyList()

    /** The screen opened before the apps were read; it picks one when they are. */
    private var pickWhenLoaded = false
    private var playingWhenOpened: String? = null
    private var host: MediaBrowserHost? = null

    private var view = MediaView.BROWSE
    private var previousView = MediaView.BROWSE
    private var tab = 0
    private var path: List<Crumb> = emptyList()
    private var scrolls: List<Int> = emptyList()
    private var query = ""
    private var keyboard = false
    private var numbers = false
    private var showPlaybackOnConnect = false
    private var artVersion = 0

    init {
        painter.art = art::get
    }

    private var area: PixelRect? = null
    private var density = 1f
    private var scale = 1f

    /** Where the screen is drawn now, or null while it's closed. */
    var layout: MediaLayout? = null
        private set

    override var isOpen = false
        private set

    /**
     * Opens the screen. [playingPackage] is the app playing on the phone, if
     * rustauto knows it; that app is shown if it's a media app. Otherwise the
     * app shown last, else the only one, else the app switcher.
     */
    fun open(playingPackage: String?) {
        isOpen = true
        takeInstalledApps()
        pickWhenLoaded = !installed.loaded
        playingWhenOpened = playingPackage
        pickApp(playingPackage)
        Log.i(TAG, "media screen: open, ${apps.size} media apps, showing ${host?.let { LogNames.app(it.app.packageName) } ?: "the app list"}")
        relayout()
    }

    /** Shows the app for [open], or the app switcher. */
    private fun pickApp(playingPackage: String?) {
        val current = host
        val playing = playingPackage?.let { pkg -> apps.firstOrNull { it.packageName == pkg } }
        when {
            playing != null && playing.packageName != current?.app?.packageName -> switchTo(playing, showPlayback = true)
            current != null -> {
                if (current.connection == Connection.FAILED) current.connect()
                if (current.playback?.playing == true && view != MediaView.SEARCH) view = MediaView.PLAYBACK
            }
            else -> {
                val saved = HostSettings.mediaApp(context)?.let { pkg -> apps.firstOrNull { it.packageName == pkg } }
                val pick = saved ?: apps.singleOrNull()
                if (pick != null) switchTo(pick, showPlayback = true) else showApps()
            }
        }
    }

    /** [InstalledApps] read the apps again: an open screen takes them in. */
    fun onAppsChanged() {
        if (!isOpen) return
        takeInstalledApps()
        if (pickWhenLoaded) {
            pickWhenLoaded = false
            pickApp(playingWhenOpened)
        }
        relayout()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        touch.cancel()
        keyboard = false
        art.request(emptyList())
        layout = null
        painter.show(null)
        Log.i(TAG, "media screen: closed")
    }

    /** Day or night colours, set by the scene before it renders. */
    override var theme: CarTheme = CarTheme.NIGHT

    /** Lays the screen out in [area] (everything beside the rail). */
    override fun place(area: PixelRect, density: Float, scale: Float) {
        if (area != this.area || density != this.density || scale != this.scale) touch.cancel()
        this.area = area
        this.density = density
        this.scale = scale
        if (isOpen) relayout()
    }

    /** Once a second while open: the progress bar, and picking up a refused app's session once it plays. */
    fun tick() {
        if (!isOpen) return
        val h = host
        if (h != null && h.findSession()) return // the host's listener lays out again
        render()
    }

    /** A finger went down at ([x], [y]). Returns false if it's not on the screen. */
    override fun press(x: Int, y: Int, timeMs: Long): Boolean {
        val current = layout ?: return false
        val target = current.hitTest(x, y) ?: return false
        touch.press(y, timeMs, target.takeIf { it != MediaTarget.Surface }, scrolls = current.scrollsAt(x, y))
        render()
        return true
    }

    /** The finger that [press] took moved or came up. */
    override fun onTouch(action: Int, x: Int, y: Int, timeMs: Long) {
        val current = layout ?: return
        when (action) {
            TouchMapping.ACTION_DRAG -> if (touch.drag(y, timeMs, current.px(1f), current.hitTest(x, y))) relayout() else render()
            TouchMapping.ACTION_RELEASE -> {
                val tapped = touch.release(timeMs, current.px(1f), current.hitTest(x, y))
                render()
                tapped?.let { tap(it, x) }
            }
        }
    }

    override fun cancel() {
        touch.cancel()
        render()
    }

    override fun stop() {
        isOpen = false
        touch.cancel()
        host?.release()
        host = null
        art.stop()
        painter.show(null)
    }

    private fun takeInstalledApps() {
        apps = installed.mediaApps
        for (app in apps) app.icon?.let { art.putDrawable(MediaArt.appIcon(app.packageName), it) }
    }

    private fun switchTo(app: MediaApp, showPlayback: Boolean) {
        host?.release()
        tab = 0
        path = emptyList()
        scrolls = emptyList()
        touch.reset()
        query = ""
        keyboard = false
        view = MediaView.BROWSE
        showPlaybackOnConnect = showPlayback
        HostSettings.saveMediaApp(context, app.packageName, CarProfiles.active(context))
        val created = MediaBrowserHost(context, app, art) { onHostChanged() }
        host = created
        created.connect()
    }

    private fun onHostChanged() {
        val h = host ?: return
        if (showPlaybackOnConnect && h.playback?.empty == false) {
            showPlaybackOnConnect = false
            if (h.playback?.playing == true && view == MediaView.BROWSE && path.isEmpty()) view = MediaView.PLAYBACK
        }
        if (h.connection == Connection.REFUSED || h.connection == Connection.FAILED) showPlaybackOnConnect = false
        if (isOpen) relayout()
    }

    private fun showApps() {
        if (view != MediaView.APPS) previousView = view
        view = MediaView.APPS
        touch.reset()
        keyboard = false
    }

    private fun tap(target: MediaTarget, x: Int) {
        val h = host
        Log.i(TAG, "media screen tap: ${describe(target)}")
        when (target) {
            MediaTarget.Back -> back()
            MediaTarget.Apps -> showApps()
            MediaTarget.Search -> {
                view = MediaView.SEARCH
                keyboard = true
                numbers = false
                query = ""
                touch.reset()
                h?.clearSearch()
            }
            MediaTarget.NowPlaying -> view = MediaView.PLAYBACK
            MediaTarget.Browse -> {
                view = MediaView.BROWSE
                touch.reset()
            }
            MediaTarget.Queue -> {
                h?.restoreQueueArt()
                view = MediaView.QUEUE
                touch.reset()
                relayout()
                val active = h?.playback?.activeQueueId
                val index = h?.queue?.indexOfFirst { it.id == active } ?: -1
                if (index > 0) touch.reset(layout?.queueScrollTo(index) ?: 0)
            }
            MediaTarget.SearchBox -> keyboard = true
            is MediaTarget.Tab -> if (target.index != tab) {
                tab = target.index
                path = emptyList()
                scrolls = emptyList()
                touch.reset()
            }
            is MediaTarget.Item -> openItem(target.item)
            is MediaTarget.QueueItem -> {
                h?.skipToQueueItem(target.id)
                view = MediaView.PLAYBACK
            }
            is MediaTarget.App -> {
                val app = apps.firstOrNull { it.packageName == target.packageName }
                if (app != null && app.packageName != h?.app?.packageName) {
                    switchTo(app, showPlayback = true)
                } else {
                    view = previousView
                }
            }
            is MediaTarget.KeyTarget -> type(target.key)
            MediaTarget.PlayPause -> h?.playPause()
            MediaTarget.Previous -> h?.previous()
            MediaTarget.Next -> h?.next()
            is MediaTarget.Custom -> h?.custom(target.action)
            MediaTarget.Seek -> layout?.seekFraction(x)?.let { h?.seekTo(it) }
            MediaTarget.Action -> messageAction()
            MediaTarget.Surface -> Unit
        }
        relayout()
    }

    private fun back() {
        when (view) {
            MediaView.BROWSE -> if (path.isNotEmpty()) {
                path.lastOrNull()?.let { host?.unload(it.id) }
                path = path.dropLast(1)
                touch.reset(scrolls.lastOrNull() ?: 0)
                scrolls = scrolls.dropLast(1)
            }
            MediaView.SEARCH -> if (keyboard && host?.searchResults != null) {
                keyboard = false
            } else {
                host?.clearSearch()
                keyboard = false
                view = MediaView.BROWSE
                touch.reset()
            }
            MediaView.QUEUE -> view = MediaView.PLAYBACK
            MediaView.APPS -> view = if (previousView == MediaView.APPS) MediaView.BROWSE else previousView
            MediaView.PLAYBACK -> view = MediaView.BROWSE
        }
    }

    private fun openItem(item: BrowseItem) {
        val h = host ?: return
        if (item.browsable) {
            scrolls = scrolls + touch.offset
            path = path + Crumb(item.id, item.title, item.childStyle)
            touch.reset()
            if (view == MediaView.SEARCH) {
                view = MediaView.BROWSE
                keyboard = false
            }
            h.load(item.id)
        } else if (item.playable) {
            h.play(item)
            // Android Auto shows Now Playing once something starts.
            view = MediaView.PLAYBACK
            keyboard = false
        }
    }

    private fun type(key: Key) {
        when (key) {
            Key.Mode -> numbers = !numbers
            Key.Search -> {
                // The query stays out of the log.
                Log.i(TAG, "media screen: search for ${query.length} characters")
                keyboard = false
                touch.reset()
                if (query.isNotBlank()) host?.search(query.trim())
            }
            else -> query = Keyboard.type(query, key)
        }
    }

    private fun messageAction() {
        val h = host
        when (layout?.message?.action) {
            MessageAction.RETRY -> when {
                h == null -> showApps()
                h.connection == Connection.FAILED || h.connection == Connection.NONE -> h.connect()
                view == MediaView.SEARCH && query.isNotBlank() -> h.search(query.trim())
                else -> folderId(h)?.let { id ->
                    h.children.remove(id)
                    h.load(id)
                }
            }
            MessageAction.OTHER_APP -> showApps()
            MessageAction.START_APP -> h?.start()
            MessageAction.FIX_ERROR -> h?.fixError()
            null -> Unit
        }
    }

    /** The root's tabs, when its children are two to four folders (Android Auto's rule). */
    private fun tabs(h: MediaBrowserHost): List<MediaTab> {
        val rootItems = (h.root?.let { h.children[it] } as? NodeContent.Loaded)?.items ?: return emptyList()
        if (rootItems.size !in 2..MediaBrowserHost.MAX_TABS || !rootItems.all { it.browsable }) return emptyList()
        return rootItems.map { MediaTab(it.id, it.title, it.art, it.childStyle) }
    }

    /** The folder the browse view shows: the last opened, else the tab, else the root (or its only folder). */
    private fun folderId(h: MediaBrowserHost): String? {
        path.lastOrNull()?.let { return it.id }
        val root = h.root ?: return null
        val tabs = tabs(h)
        if (tabs.isNotEmpty()) return tabs[tab.coerceIn(0, tabs.lastIndex)].id
        val rootItems = (h.children[root] as? NodeContent.Loaded)?.items
        val only = rootItems?.singleOrNull()
        return if (only != null && only.browsable) only.id else root
    }

    private fun model(): MediaModel {
        val h = host
        val entries = apps.map { MediaAppEntry(it.packageName, it.label, MediaArt.appIcon(it.packageName)) }
        val app = h?.app?.let { a -> entries.firstOrNull { it.packageName == a.packageName } ?: MediaAppEntry(a.packageName, a.label, null) }
        if (h == null) {
            return MediaModel(view = MediaView.APPS, apps = entries, appsLoading = !installed.loaded, scroll = touch.offset)
        }
        val tabs = tabs(h)
        if (tab > tabs.lastIndex) tab = 0
        val folder = folderId(h)
        if (folder != null && h.connection == Connection.CONNECTED && h.children[folder] == null) h.load(folder)
        return MediaModel(
            view = view,
            apps = entries,
            appsLoading = !installed.loaded,
            app = app,
            connection = h.connection,
            tabs = tabs,
            tab = tab,
            path = path,
            content = folder?.let { h.children[it] } ?: if (h.connection == Connection.CONNECTED) NodeContent.Loading else null,
            searchSupported = h.searchSupported,
            query = query,
            keyboard = keyboard,
            numbers = numbers,
            searchResults = h.searchResults,
            playback = h.playback,
            queue = h.queue,
            queueTitle = h.queueTitle,
            scroll = touch.offset,
        )
    }

    private fun relayout() {
        val a = area
        if (!isOpen || a == null) {
            layout = null
            painter.show(null)
            return
        }
        val m = model()
        if (host == null) view = MediaView.APPS
        val next = MediaLayout.compute(m, a, density, scale, painter.measure)
        layout = next
        touch.clamp(next.maxScroll)
        val wanted = next.visibleArt() + next.tabs.mapNotNull { m.tabs.getOrNull(it.index)?.icon } +
            listOfNotNull(m.playback?.art.takeIf { m.view == MediaView.PLAYBACK }) +
            m.playback?.custom.orEmpty().mapNotNull { it.icon }
        art.request(wanted)
        show(m, next)
    }

    /** Hands the painter what to draw now. */
    override fun render() {
        if (!isOpen) return
        val current = layout ?: return
        show(model(), current)
    }

    private fun show(m: MediaModel, l: MediaLayout) {
        val position = m.playback?.position?.at(SystemClock.elapsedRealtime())?.let { it / 1000 * 1000 } ?: 0L
        painter.show(MediaFrame(m, l, touch.pressed, position, artVersion, theme))
    }

    private fun describe(target: MediaTarget): String = when (target) {
        is MediaTarget.Item -> "item" + if (target.item.browsable) " (folder)" else ""
        is MediaTarget.App -> LogNames.app(target.packageName)
        is MediaTarget.Tab -> "tab ${target.index}"
        is MediaTarget.KeyTarget -> "key"
        is MediaTarget.Custom -> "custom action"
        is MediaTarget.QueueItem -> "queue item"
        else -> target.toString().lowercase()
    }

    private companion object {
        const val TAG = "rustauto"
    }
}
