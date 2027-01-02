package ca.gureet.rustauto.mediascreen

import ca.gureet.rustauto.media.PlaybackPosition

/**
 * How a media app asks for its items to be drawn: Android Auto's content
 * style hints (`android.media.browse.CONTENT_STYLE_*_HINT`), values 1 to 4.
 */
enum class ItemStyle {
    LIST,
    GRID,

    /** A list of categories: small, tinted icons instead of art. */
    CATEGORY_LIST,

    /** A grid of categories: small, tinted icons instead of art. */
    CATEGORY_GRID,
    ;

    val grid: Boolean get() = this == GRID || this == CATEGORY_GRID
    val category: Boolean get() = this == CATEGORY_LIST || this == CATEGORY_GRID

    companion object {
        /** The style for a hint's value, or null for 0 or anything unknown. */
        fun fromHint(value: Int): ItemStyle? = when (value) {
            1 -> LIST
            2 -> GRID
            3 -> CATEGORY_LIST
            4 -> CATEGORY_GRID
            else -> null
        }
    }
}

/**
 * The styles for a node's children: one for browsable items (folders) and
 * one for playable ones. The root's extras set them for the whole tree; a
 * browsable item's extras set them for its own children.
 */
data class ContentStyle(val browsable: ItemStyle, val playable: ItemStyle) {
    /** The style for one item: its own single-item hint, else by whether it opens a folder. */
    fun forItem(browsable: Boolean, single: ItemStyle?): ItemStyle =
        single ?: if (browsable) this.browsable else playable

    /** These styles with an item's (or the root's) hints laid over them; 0 keeps the current one. */
    fun overriddenBy(browsableHint: Int, playableHint: Int): ContentStyle = ContentStyle(
        browsable = ItemStyle.fromHint(browsableHint) ?: browsable,
        playable = ItemStyle.fromHint(playableHint) ?: playable,
    )

    companion object {
        /** Android Auto's default when an app gives no hints. */
        val DEFAULT = ContentStyle(ItemStyle.LIST, ItemStyle.LIST)
    }
}

/**
 * An image the media screen draws: album art, a tab's icon, an app icon or a
 * custom action's icon. The loader on the phone side turns it into a bitmap
 * ([value] is a URI, or a key for an image the app sent inline); the layout
 * only needs to know there is one. [app] is the media app that gave a URI,
 * which decides whether a web address may be loaded.
 */
data class ArtKey(val value: String, val app: String? = null)

/** One item in a media app's browse tree (`MediaBrowser.MediaItem`), ready to draw. */
data class BrowseItem(
    val id: String,
    val title: String,
    val subtitle: String = "",
    /** Opens a folder of more items. */
    val browsable: Boolean = false,
    /** Plays when tapped (`playFromMediaId`). An item can be both; a tap then opens it. */
    val playable: Boolean = false,
    val art: ArtKey? = null,
    val style: ItemStyle = ItemStyle.LIST,
    /** `CONTENT_STYLE_GROUP_TITLE_HINT`: consecutive items with the same title go under one heading. */
    val group: String? = null,
    val explicit: Boolean = false,
    val downloaded: Boolean = false,
    /** How far through it is (podcasts, audiobooks), 0 to 1; null when the app doesn't say. */
    val progress: Float? = null,
    /** Finished, for podcasts and audiobooks. */
    val played: Boolean = false,
    /** The styles this item's own children use when it's opened. */
    val childStyle: ContentStyle = ContentStyle.DEFAULT,
)

/** What's known about one level of the browse tree, or a search. */
sealed interface NodeContent {
    data object Loading : NodeContent

    data class Loaded(val items: List<BrowseItem>) : NodeContent

    /** The app sent an error, or didn't answer. */
    data class Failed(val reason: String) : NodeContent
}

/** A tab along the top of the browse view: one of the root's browsable children. */
data class MediaTab(val id: String, val title: String, val icon: ArtKey?, val style: ContentStyle)

/** A folder the driver opened, for the back button and the header's title. */
data class Crumb(val id: String, val title: String, val style: ContentStyle)

/** One of the app's own buttons for the Now Playing view (`PlaybackState.CustomAction`). */
data class CustomControl(val action: String, val name: String, val icon: ArtKey?)

/** What the app is playing, from its media session. */
data class PlaybackInfo(
    val title: String,
    val subtitle: String,
    val album: String = "",
    val art: ArtKey? = null,
    val position: PlaybackPosition,
    val buffering: Boolean = false,
    val canPrevious: Boolean = true,
    val canNext: Boolean = true,
    val canSeek: Boolean = false,
    /** The app keeps the Previous and Next slots even when it can't skip, so custom actions don't move. */
    val reservePrevious: Boolean = false,
    val reserveNext: Boolean = false,
    val custom: List<CustomControl> = emptyList(),
    /** The app's error message (`PlaybackState.STATE_ERROR`), if any. */
    val error: String? = null,
    /** The label of the app's fix for the error, such as "Sign in"; the fix opens on the phone. */
    val errorAction: String? = null,
    /** The media id of what's playing, to mark it in lists. */
    val mediaId: String? = null,
    val activeQueueId: Long? = null,
) {
    val playing: Boolean get() = position.playing

    /** Nothing to show yet: no title and no error. */
    val empty: Boolean get() = title.isEmpty() && subtitle.isEmpty() && error == null
}

/** One entry in the app's play queue (`MediaSession.QueueItem`). */
data class QueueEntry(val id: Long, val title: String, val subtitle: String, val art: ArtKey?)

/** A media app the driver can switch to. */
data class MediaAppEntry(val packageName: String, val label: String, val icon: ArtKey?)

/** How the connection to the current app's `MediaBrowserService` stands. */
enum class Connection {
    /** No app picked yet. */
    NONE,
    CONNECTING,
    CONNECTED,

    /** The app turned rustauto down (`onConnectionFailed`): it only lets some apps, such as Android Auto, browse it. */
    REFUSED,

    /** The app let rustauto in but gave it nothing to browse, which is how some apps turn down callers they don't know. */
    EMPTY,

    /** The app didn't answer in time, or its service went away. */
    FAILED,
}

/** The media screen's views. */
enum class MediaView {
    /** The big Now Playing view: art, title, progress and controls. */
    PLAYBACK,

    /** The app's browse tree: tabs, folders, lists and grids. */
    BROWSE,

    SEARCH,

    /** The app's play queue. */
    QUEUE,

    /** The list of media apps to switch to. */
    APPS,
}

/** Everything the media screen shows at one moment; the layout and the painter work from this. */
data class MediaModel(
    val view: MediaView,
    val apps: List<MediaAppEntry> = emptyList(),
    /** The phone's media apps are still being read, so [apps] is empty for now. */
    val appsLoading: Boolean = false,
    val app: MediaAppEntry? = null,
    val connection: Connection = Connection.NONE,
    val tabs: List<MediaTab> = emptyList(),
    val tab: Int = 0,
    /** Folders opened below the root or the current tab, last is shown. */
    val path: List<Crumb> = emptyList(),
    /** The children of the shown folder (or the root, or the tab). */
    val content: NodeContent? = null,
    val searchSupported: Boolean = false,
    val query: String = "",
    val keyboard: Boolean = false,
    val numbers: Boolean = false,
    val searchResults: NodeContent? = null,
    val playback: PlaybackInfo? = null,
    val queue: List<QueueEntry> = emptyList(),
    val queueTitle: String? = null,
    /** How far the list or grid is scrolled, in pixels. */
    val scroll: Int = 0,
) {
    /** The browse view's folder header: back and its title, rather than the app and its tabs. */
    val inFolder: Boolean get() = path.isNotEmpty()

    val showTabs: Boolean get() = view == MediaView.BROWSE && !inFolder && tabs.size >= 2

    /** There's something to go back to from the Now Playing view. */
    val hasPlayback: Boolean get() = playback?.empty == false
}
