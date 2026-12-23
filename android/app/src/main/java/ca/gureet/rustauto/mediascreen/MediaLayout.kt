package ca.gureet.rustauto.mediascreen

import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.template.Key
import ca.gureet.rustauto.template.KeyRect
import ca.gureet.rustauto.template.Keyboard
import ca.gureet.rustauto.template.TextMeasure
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Something on the media screen that takes taps. */
sealed interface MediaTarget {
    data object Back : MediaTarget

    /** The app's name in the header: opens the app switcher. */
    data object Apps : MediaTarget

    data object Search : MediaTarget

    /** Opens the Now Playing view. */
    data object NowPlaying : MediaTarget

    /** Opens the browse view. */
    data object Browse : MediaTarget

    data object Queue : MediaTarget

    data object SearchBox : MediaTarget

    data class Tab(val index: Int) : MediaTarget

    data class Item(val item: BrowseItem) : MediaTarget

    data class QueueItem(val id: Long) : MediaTarget

    data class App(val packageName: String) : MediaTarget

    data class KeyTarget(val key: Key) : MediaTarget

    data object PlayPause : MediaTarget

    data object Previous : MediaTarget

    data object Next : MediaTarget

    data class Custom(val action: String) : MediaTarget

    /** The progress bar: seeks to where it's tapped. */
    data object Seek : MediaTarget

    /** The button under a message ([MediaMessage.action]). */
    data object Action : MediaTarget

    /** Part of the media screen with nothing tappable under the finger. */
    data object Surface : MediaTarget
}

/** A button at [rect]. */
data class MediaButton(val target: MediaTarget, val rect: PixelRect)

enum class CellKind {
    /** A group's heading (`CONTENT_STYLE_GROUP_TITLE_HINT`). */
    GROUP,

    /** An item drawn as a list row. */
    ROW,

    /** An item drawn as a grid tile. */
    TILE,
    QUEUE_ROW,
    APP_TILE,
}

/** One row, tile or heading of a list, on screen after scrolling. */
data class MediaCell(
    val kind: CellKind,
    val rect: PixelRect,
    /** What a tap does; null for a heading. */
    val target: MediaTarget?,
    val title: String,
    val subtitle: String = "",
    val art: ArtKey? = null,
    val item: BrowseItem? = null,
    /** What's playing, the queue's current entry, or the app in use. */
    val current: Boolean = false,
)

/** A tab at [rect]; [icon] when its icon fits beside the title. */
data class TabSlot(val index: Int, val rect: PixelRect, val icon: Boolean)

/** Where the Now Playing view's parts go. */
data class PlaybackSlots(
    val art: PixelRect?,
    val title: PixelRect,
    val subtitle: PixelRect,
    val album: PixelRect?,
    /** The bar and the times under it. */
    val progress: PixelRect,
    /** Left to right: the app's custom actions, Previous, Play/Pause, Next. */
    val controls: List<MediaButton>,
)

/** What a message's button does. */
enum class MessageAction {
    /** Connect to the app again, or load the folder again. */
    RETRY,

    /** Open the app switcher. */
    OTHER_APP,

    /** Send the app a Play media button, which starts most apps without browsing. */
    START_APP,

    /** Run the app's fix for its playback error (it opens on the phone). */
    FIX_ERROR,
}

/** A message in place of content: connecting, loading, empty, or why an app can't be browsed. */
data class MediaMessage(
    val title: String,
    val detail: String? = null,
    val action: MessageAction? = null,
    val actionLabel: String? = null,
)

/**
 * The media screen ([MediaModel]) in pixels of the visible area, inside
 * [area]: everything beside (or above) rustauto's rail. Laid out the way
 * Android Auto shows a media app:
 *
 * - a header with the app's icon and name (a tap switches apps), or back
 *   and the folder's title, and buttons for search, Now Playing, browse and
 *   the queue;
 * - the browse view's tabs (the root's browsable children, up to four), in
 *   the header when they fit and in a row under it when they don't;
 * - lists and grids per the app's content style hints, with group headings,
 *   scrolled by dragging;
 * - the Now Playing view: big art beside the title, artist, album,
 *   progress and controls (art above them on a portrait screen);
 * - search with rustauto's keyboard, the queue, and the app switcher.
 *
 * Sizes are in dp, scaled by the head unit's dpi and the dashboard's UI
 * scale. Pure Kotlin, unit tested on the JVM.
 */
data class MediaLayout(
    val area: PixelRect,
    /** Pixels per dp. */
    val density: Float,
    /** The dashboard's UI scale. */
    val scale: Float,
    val header: PixelRect,
    /** Back, the app's name, and the buttons at the header's end. */
    val headerButtons: List<MediaButton>,
    /** The app's icon and name, at the header's start. */
    val chip: PixelRect?,
    /** Where the folder's or view's title goes. */
    val title: PixelRect?,
    val titleText: String?,
    val searchBox: PixelRect?,
    val tabs: List<TabSlot>,
    /** The row under the header that holds the tabs when they don't fit in it. */
    val tabRow: PixelRect?,
    /** Where lists and grids scroll; cells are clipped to it. */
    val content: PixelRect?,
    val cells: List<MediaCell>,
    val scroll: Int,
    val maxScroll: Int,
    val playback: PlaybackSlots?,
    val message: MediaMessage?,
    val messageRect: PixelRect?,
    val messageButton: PixelRect?,
    val keyboard: PixelRect?,
    val keys: List<KeyRect>,
) {
    /** [value] dp in pixels. */
    fun px(value: Float): Float = value * density * scale

    /** The tappable thing under ([x], [y]), [MediaTarget.Surface] elsewhere on the screen, or null outside it. */
    fun hitTest(x: Int, y: Int): MediaTarget? {
        if (!contains(area, x, y, 0)) return null
        keys.firstOrNull { contains(it.rect, x, y, 0) }?.let { return MediaTarget.KeyTarget(it.key) }
        keyboard?.let { if (contains(it, x, y, 0)) return MediaTarget.Surface }
        val slop = px(TOUCH_SLOP_DP).roundToInt()
        if (contains(header, x, y, 0)) {
            nearest(headerButtons, x, y, slop)?.let { return it.target }
            searchBox?.let { if (contains(it, x, y, 0)) return MediaTarget.SearchBox }
            tabs.firstOrNull { contains(it.rect, x, y, 0) }?.let { return MediaTarget.Tab(it.index) }
            return MediaTarget.Surface
        }
        tabRow?.let { row ->
            if (contains(row, x, y, 0)) {
                return tabs.firstOrNull { contains(it.rect, x, y, 0) }?.let { MediaTarget.Tab(it.index) } ?: MediaTarget.Surface
            }
        }
        messageButton?.let { if (contains(it, x, y, slop)) return MediaTarget.Action }
        playback?.let { slots ->
            nearest(slots.controls, x, y, slop)?.let { return it.target }
            val bar = slots.progress
            if (contains(PixelRect(bar.left, bar.top - slop, bar.width, px(SEEK_TOUCH_DP).roundToInt()), x, y, 0)) {
                return MediaTarget.Seek
            }
        }
        content?.let { c ->
            if (contains(c, x, y, 0)) {
                return cells.firstOrNull { contains(it.rect, x, y, 0) }?.target ?: MediaTarget.Surface
            }
        }
        return MediaTarget.Surface
    }

    /** Whether a drag at ([x], [y]) scrolls the list. */
    fun scrollsAt(x: Int, y: Int): Boolean {
        val c = content ?: return false
        return maxScroll > 0 && contains(c, x, y, 0)
    }

    /** Where along the progress bar [x] is, 0 to 1. */
    fun seekFraction(x: Int): Float? {
        val bar = playback?.progress ?: return null
        if (bar.width <= 0) return null
        return ((x - bar.left).toFloat() / bar.width).coerceIn(0f, 1f)
    }

    /**
     * The scroll that puts queue entry [index] a third of the way down the
     * list, so the queue opens at what's playing.
     */
    fun queueScrollTo(index: Int): Int {
        val c = content ?: return 0
        return (index * px(QUEUE_ROW_DP).roundToInt() - c.height / 3).coerceIn(0, maxScroll)
    }

    /** The items whose art is on screen, for the art loader. */
    fun visibleArt(): List<ArtKey> = cells.mapNotNull { it.art }

    companion object {
        const val HEADER_DP = 64f
        const val HEADER_PADDING_DP = 8f
        const val KEYBOARD_INSET_DP = 12f
        const val HEADER_BUTTON_DP = 48f
        const val HEADER_TEXT_DP = 20f
        const val CHIP_ICON_DP = 32f
        const val CHIP_MAX_TEXT_DP = 220f
        const val CHEVRON_DP = 20f

        const val TAB_ROW_DP = 52f
        const val TAB_HEIGHT_DP = 44f
        const val TAB_PADDING_DP = 18f
        const val TAB_ICON_DP = 22f
        const val TAB_GAP_DP = 6f
        const val TAB_MIN_DP = 88f
        const val TAB_MAX_DP = 260f
        const val TAB_TEXT_DP = 16f

        const val CONTENT_PADDING_DP = 16f
        const val LIST_MAX_DP = 960f
        const val ROW_DP = 72f
        const val CATEGORY_ROW_DP = 56f
        const val ROW_ART_DP = 56f
        const val CATEGORY_ICON_DP = 28f
        const val ROW_TITLE_DP = 18f
        const val ROW_TEXT_DP = 15f
        const val GROUP_DP = 44f
        const val GROUP_TEXT_DP = 16f

        const val TILE_MIN_DP = 132f
        const val TILE_GAP_DP = 12f
        const val TILE_TEXT_DP = 52f
        const val CATEGORY_TILE_DP = 88f
        const val QUEUE_ROW_DP = 64f
        const val QUEUE_ART_DP = 48f
        const val APP_TILE_MIN_DP = 120f
        const val APP_TILE_DP = 132f
        const val APP_ICON_DP = 64f

        const val PLAYBACK_PADDING_DP = 24f
        const val ART_MAX_DP = 320f
        const val ART_MIN_DP = 96f

        /** Art above the text (portrait) can be smaller than beside it. */
        const val STACKED_ART_MIN_DP = 64f
        const val ART_GAP_DP = 32f
        const val TITLE_LINE_DP = 34f
        const val TITLE_TEXT_DP = 26f
        const val SUBTITLE_LINE_DP = 28f
        const val SUBTITLE_TEXT_DP = 19f
        const val ALBUM_LINE_DP = 24f
        const val ALBUM_TEXT_DP = 16f
        const val PROGRESS_DP = 30f
        const val PLAY_DP = 76f
        const val SKIP_DP = 60f
        const val CUSTOM_DP = 52f
        const val CONTROL_GAP_DP = 16f
        const val NARROW_COLUMN_DP = 300f
        const val SEEK_TOUCH_DP = 28f

        /** At most this many of the app's custom actions show, beside the transport buttons. */
        const val MAX_CUSTOM = 2

        const val MESSAGE_MAX_DP = 520f
        const val MESSAGE_TITLE_DP = 22f
        const val MESSAGE_TEXT_DP = 16f
        const val MESSAGE_BUTTON_DP = 52f

        const val TOUCH_SLOP_DP = 8f

        /** Lays out [model] in [area] at [density] pixels per dp and UI [scale]. */
        fun compute(model: MediaModel, area: PixelRect, density: Float, scale: Float, measure: TextMeasure): MediaLayout =
            Builder(model, area, density.coerceAtLeast(0.1f), scale.coerceAtLeast(0.1f), measure).build()

        /** The message shown in place of [model]'s content, if any. */
        fun message(model: MediaModel): MediaMessage? {
            val name = model.app?.label ?: "The app"
            return when (model.view) {
                MediaView.APPS -> when {
                    model.apps.isNotEmpty() -> null
                    model.appsLoading -> MediaMessage("Looking for media apps…")
                    else -> MediaMessage("No media apps found", "rustauto lists apps that work with Android Auto.")
                }
                MediaView.QUEUE -> if (model.queue.isEmpty()) MediaMessage("The queue is empty") else null
                MediaView.PLAYBACK -> playbackMessage(model, name)
                MediaView.BROWSE -> connectionMessage(model, name) ?: contentMessage(model.content)
                MediaView.SEARCH -> connectionMessage(model, name) ?: when {
                    model.searchResults == null -> if (model.keyboard) null else MediaMessage("Search $name")
                    else -> contentMessage(model.searchResults, empty = "No results")
                }
            }
        }

        private fun playbackMessage(model: MediaModel, name: String): MediaMessage? {
            val playback = model.playback
            if (playback?.error != null) {
                val label = playback.errorAction
                return MediaMessage(playback.error, null, label?.let { MessageAction.FIX_ERROR }, label)
            }
            if (playback != null && !playback.empty) return null
            return when (model.connection) {
                Connection.NONE -> MediaMessage("Choose a media app", action = MessageAction.OTHER_APP, actionLabel = "Media apps")
                Connection.CONNECTING -> MediaMessage("Connecting to $name…")
                Connection.REFUSED, Connection.EMPTY -> MediaMessage(
                    "Nothing playing",
                    "Start $name here or on the phone; rustauto shows it and its controls work.",
                    MessageAction.START_APP,
                    "Play $name",
                )
                Connection.FAILED -> connectionMessage(model, name)
                Connection.CONNECTED -> MediaMessage(
                    "Nothing playing",
                    if (model.searchSupported) "Pick something in Browse or Search." else "Pick something in Browse.",
                )
            }
        }

        private fun connectionMessage(model: MediaModel, name: String): MediaMessage? = when (model.connection) {
            Connection.NONE -> MediaMessage("Choose a media app", action = MessageAction.OTHER_APP, actionLabel = "Media apps")
            Connection.CONNECTING -> MediaMessage("Connecting to $name…")
            Connection.REFUSED -> MediaMessage(
                "$name doesn't let rustauto browse it",
                "It only lets Android Auto and a few other apps in. Music you start on the phone still shows in Now Playing.",
                if (model.apps.size > 1) MessageAction.OTHER_APP else MessageAction.START_APP,
                if (model.apps.size > 1) "Other media apps" else "Play $name",
            )
            Connection.EMPTY -> MediaMessage(
                "$name shows rustauto nothing to browse",
                "Some apps only fill this in for Android Auto. Music you start on the phone still shows in Now Playing.",
                if (model.apps.size > 1) MessageAction.OTHER_APP else MessageAction.START_APP,
                if (model.apps.size > 1) "Other media apps" else "Play $name",
            )
            Connection.FAILED -> MediaMessage("$name isn't answering", null, MessageAction.RETRY, "Try again")
            Connection.CONNECTED -> null
        }

        private fun contentMessage(content: NodeContent?, empty: String = "Nothing here"): MediaMessage? = when (content) {
            null, NodeContent.Loading -> MediaMessage("Loading…")
            is NodeContent.Failed -> MediaMessage(content.reason, null, MessageAction.RETRY, "Try again")
            is NodeContent.Loaded -> if (content.items.isEmpty()) MediaMessage(empty) else null
        }

        /**
         * How many grid columns fit [width] pixels with tiles at least
         * [minTile] wide and [gap] between them; at least one.
         */
        fun columns(width: Int, minTile: Int, gap: Int): Int =
            ((width + gap) / (minTile + gap).coerceAtLeast(1)).coerceAtLeast(1)

        private fun contains(r: PixelRect, x: Int, y: Int, slop: Int): Boolean =
            x >= r.left - slop && x < r.right + slop && y >= r.top - slop && y < r.bottom + slop

        private fun nearest(buttons: List<MediaButton>, x: Int, y: Int, slop: Int): MediaButton? = buttons
            .filter { contains(it.rect, x, y, slop) }
            .minByOrNull {
                val dx = (x - (it.rect.left + it.rect.width / 2)).toLong()
                val dy = (y - (it.rect.top + it.rect.height / 2)).toLong()
                dx * dx + dy * dy
            }
    }

    /** Builds one layout; kept separate so each view reads top to bottom. */
    private class Builder(
        val model: MediaModel,
        val area: PixelRect,
        val density: Float,
        val scale: Float,
        val measure: TextMeasure,
    ) {
        fun px(dp: Float): Int = (dp * density * scale).roundToInt()

        val header = PixelRect(area.left, area.top, area.width, min(px(HEADER_DP), area.height / 3).coerceAtLeast(1))
        val headerButtons = mutableListOf<MediaButton>()
        var chip: PixelRect? = null
        var title: PixelRect? = null
        var titleText: String? = null
        var searchBox: PixelRect? = null
        var tabs: List<TabSlot> = emptyList()
        var tabRow: PixelRect? = null
        var content: PixelRect? = null
        var cells: List<MediaCell> = emptyList()
        var scroll = 0
        var maxScroll = 0
        var playback: PlaybackSlots? = null
        var keyboard: PixelRect? = null
        var keys: List<KeyRect> = emptyList()
        var messageRect: PixelRect? = null
        var messageButton: PixelRect? = null
        val message = message(model)

        fun build(): MediaLayout {
            header()
            val bodyTop = tabRow?.bottom ?: header.bottom
            var bodyBottom = area.bottom
            if (model.view == MediaView.SEARCH && model.keyboard) {
                // Inset so the corner keys stay inside the card's rounded corners.
                val inset = px(KEYBOARD_INSET_DP)
                val height = Keyboard.height(area.bottom - header.bottom - inset, density, scale)
                val board = PixelRect(area.left + inset, area.bottom - inset - height, (area.width - 2 * inset).coerceAtLeast(1), height)
                keyboard = board
                keys = Keyboard.keys(board, model.numbers, density, scale)
                bodyBottom = board.top
            }
            val body = PixelRect(area.left, bodyTop, area.width, (bodyBottom - bodyTop).coerceAtLeast(1))
            if (message != null) {
                placeMessage(body, message)
            } else {
                when (model.view) {
                    MediaView.PLAYBACK -> model.playback?.let { playback(body, it) }
                    MediaView.BROWSE -> items(body, (model.content as? NodeContent.Loaded)?.items.orEmpty())
                    MediaView.SEARCH -> items(body, (model.searchResults as? NodeContent.Loaded)?.items.orEmpty())
                    MediaView.QUEUE -> queue(body)
                    MediaView.APPS -> apps(body)
                }
            }
            return MediaLayout(
                area = area,
                density = density,
                scale = scale,
                header = header,
                headerButtons = headerButtons,
                chip = chip,
                title = title,
                titleText = titleText,
                searchBox = searchBox,
                tabs = tabs,
                tabRow = tabRow,
                content = content,
                cells = cells,
                scroll = scroll,
                maxScroll = maxScroll,
                playback = playback,
                message = message,
                messageRect = messageRect,
                messageButton = messageButton,
                keyboard = keyboard,
                keys = keys,
            )
        }

        private fun header() {
            val pad = px(HEADER_PADDING_DP)
            val button = min(px(HEADER_BUTTON_DP), header.height)
            val buttonTop = header.top + (header.height - button) / 2
            var start = header.left + pad

            val showBack = when (model.view) {
                MediaView.BROWSE -> model.inFolder
                MediaView.SEARCH, MediaView.QUEUE -> true
                MediaView.APPS -> model.app != null
                MediaView.PLAYBACK -> false
            }
            if (showBack) {
                headerButtons += MediaButton(MediaTarget.Back, PixelRect(start, buttonTop, button, button))
                start += button + pad
            }

            // The end buttons, right to left.
            val ends = when (model.view) {
                MediaView.PLAYBACK -> listOfNotNull(
                    MediaTarget.Browse,
                    MediaTarget.Queue.takeIf { model.queue.isNotEmpty() },
                )
                MediaView.BROWSE -> listOfNotNull(
                    MediaTarget.NowPlaying.takeIf { model.hasPlayback },
                    MediaTarget.Search.takeIf { model.searchSupported && model.connection == Connection.CONNECTED },
                )
                MediaView.QUEUE -> listOf(MediaTarget.Browse)
                MediaView.SEARCH, MediaView.APPS -> emptyList()
            }
            var end = header.right - pad
            for (target in ends) {
                end -= button
                headerButtons += MediaButton(target, PixelRect(end, buttonTop, button, button))
                end -= pad
            }

            val app = model.app
            val showChip = model.view == MediaView.PLAYBACK || (model.view == MediaView.BROWSE && !model.inFolder)
            if (showChip && app != null) {
                val textSize = px(HEADER_TEXT_DP).toFloat()
                val label = min(measure.width(app.label, textSize).roundToInt(), px(CHIP_MAX_TEXT_DP))
                val switchable = model.apps.size > 1
                val wanted = px(12f) + px(CHIP_ICON_DP) + px(12f) + label + (if (switchable) px(4f) + px(CHEVRON_DP) else 0) + px(14f)
                val width = min(wanted, (end - start).coerceAtLeast(1))
                val rect = PixelRect(start, buttonTop, width, button)
                chip = rect
                if (switchable) headerButtons += MediaButton(MediaTarget.Apps, rect)
                start = rect.right + pad
            } else if (model.view == MediaView.SEARCH) {
                val rect = PixelRect(start, buttonTop, (end - start).coerceAtLeast(1), button)
                searchBox = rect
                start = rect.right
            } else {
                titleText = when (model.view) {
                    MediaView.BROWSE -> model.path.lastOrNull()?.title
                    MediaView.QUEUE -> model.queueTitle?.takeIf { it.isNotBlank() } ?: "Up next"
                    MediaView.APPS -> "Media apps"
                    else -> null
                }
                title = PixelRect(start + px(4f), header.top, (end - start - px(4f)).coerceAtLeast(1), header.height)
            }

            if (model.showTabs) tabs(start, end)
        }

        /** The tabs: in the header between the app's name and the end buttons if they fit, else in a row under it. */
        private fun tabs(start: Int, end: Int) {
            val textSize = px(TAB_TEXT_DP).toFloat()
            val pad = px(TAB_PADDING_DP)
            val gap = px(TAB_GAP_DP)
            val icon = px(TAB_ICON_DP) + px(8f)
            val widths = model.tabs.map { tab ->
                val text = measure.width(tab.title, textSize).roundToInt()
                (2 * pad + text + (if (tab.icon != null) icon else 0)).coerceIn(px(TAB_MIN_DP), px(TAB_MAX_DP))
            }
            val total = widths.sum() + gap * (widths.size - 1)
            val height = min(px(TAB_HEIGHT_DP), header.height)
            val room = end - start - 2 * px(8f)
            if (total <= room) {
                var x = start + px(8f) + (room - total) / 2
                val top = header.top + (header.height - height) / 2
                tabs = model.tabs.indices.map { i ->
                    TabSlot(i, PixelRect(x, top, widths[i], height), icon = model.tabs[i].icon != null).also { x += widths[i] + gap }
                }
                return
            }
            // Their own row: equal widths, centred, icons only where the title still fits.
            val row = PixelRect(area.left, header.bottom, area.width, px(TAB_ROW_DP))
            tabRow = row
            val side = px(CONTENT_PADDING_DP)
            val each = ((row.width - 2 * side - gap * (widths.size - 1)) / widths.size).coerceIn(1, px(TAB_MAX_DP))
            val rowTotal = each * widths.size + gap * (widths.size - 1)
            var x = row.left + (row.width - rowTotal) / 2
            val top = row.top + (row.height - height) / 2
            tabs = model.tabs.indices.map { i ->
                val fits = widths[i] <= each
                TabSlot(i, PixelRect(x, top, each, height), icon = fits && model.tabs[i].icon != null).also { x += each + gap }
            }
        }

        private fun placeMessage(body: PixelRect, m: MediaMessage) {
            val pad = px(CONTENT_PADDING_DP)
            val width = min(body.width - 2 * pad, px(MESSAGE_MAX_DP)).coerceAtLeast(1)
            val textLines = if (m.detail == null) 0 else 3
            val buttonHeight = if (m.action != null) px(MESSAGE_BUTTON_DP) + px(20f) else 0
            val height = (px(32f) + textLines * px(22f) + buttonHeight).coerceAtMost(body.height)
            val rect = PixelRect(body.left + (body.width - width) / 2, body.top + (body.height - height) / 2, width, height)
            messageRect = PixelRect(rect.left, rect.top, rect.width, rect.height - buttonHeight)
            if (m.action != null) {
                val label = m.actionLabel.orEmpty()
                val text = measure.width(label, px(MESSAGE_TEXT_DP).toFloat()).roundToInt()
                val bw = (text + px(48f)).coerceAtLeast(px(140f)).coerceAtMost(width)
                messageButton = PixelRect(rect.left + (width - bw) / 2, rect.bottom - px(MESSAGE_BUTTON_DP), bw, px(MESSAGE_BUTTON_DP))
            }
        }

        private fun playback(body: PixelRect, info: PlaybackInfo) {
            val pad = px(PLAYBACK_PADDING_DP)
            val inner = PixelRect(body.left + pad, body.top + pad / 2, (body.width - 2 * pad).coerceAtLeast(1), (body.height - pad).coerceAtLeast(1))
            val hasAlbum = info.album.isNotEmpty()
            val textHeight = px(TITLE_LINE_DP) + px(SUBTITLE_LINE_DP) + (if (hasAlbum) px(ALBUM_LINE_DP) else 0)
            val stack = textHeight + px(20f) + px(PROGRESS_DP) + px(16f) + px(PLAY_DP)

            // Art beside the text on a wide screen, above it on a narrow one.
            val sideArt = min(min(inner.height, (inner.width * 0.42f).roundToInt()), px(ART_MAX_DP))
            val column: PixelRect
            var art: PixelRect? = null
            if (inner.width - sideArt - px(ART_GAP_DP) >= px(NARROW_COLUMN_DP) && sideArt >= px(ART_MIN_DP)) {
                art = PixelRect(inner.left, inner.top + (inner.height - sideArt) / 2, sideArt, sideArt)
                val left = art.right + px(ART_GAP_DP)
                column = PixelRect(left, inner.top + ((inner.height - stack) / 2).coerceAtLeast(0), inner.right - left, min(stack, inner.height))
            } else {
                val room = inner.height - stack - px(16f)
                val size = min(min(room, inner.width), px(ART_MAX_DP))
                val fits = size >= px(STACKED_ART_MIN_DP)
                val top = inner.top + ((inner.height - stack - (if (fits) size + px(16f) else 0)) / 2).coerceAtLeast(0)
                if (fits) art = PixelRect(inner.left + (inner.width - size) / 2, top, size, size)
                val columnTop = art?.let { it.bottom + px(16f) } ?: top
                column = PixelRect(inner.left, columnTop, inner.width, min(stack, inner.bottom - columnTop).coerceAtLeast(1))
            }

            var y = column.top
            val titleRect = PixelRect(column.left, y, column.width, px(TITLE_LINE_DP)).also { y = it.bottom }
            val subtitleRect = PixelRect(column.left, y, column.width, px(SUBTITLE_LINE_DP)).also { y = it.bottom }
            val albumRect = if (hasAlbum) PixelRect(column.left, y, column.width, px(ALBUM_LINE_DP)).also { y = it.bottom } else null
            y += px(20f)
            val progress = PixelRect(column.left, y, column.width, px(PROGRESS_DP))
            y = progress.bottom + px(16f)

            playback = PlaybackSlots(art, titleRect, subtitleRect, albumRect, progress, controls(column.left, column.width, y, info))
        }

        /**
         * The control row centred in a column: custom actions take the slot
         * of a Previous or Next the app can't do (unless it reserves them),
         * and one more goes at each end, as on Android Auto.
         */
        private fun controls(left: Int, width: Int, top: Int, info: PlaybackInfo): List<MediaButton> {
            val custom = ArrayDeque(info.custom)
            val slots = mutableListOf<Pair<MediaTarget, Int>>()
            val play = px(PLAY_DP)
            val skip = px(SKIP_DP)
            val small = px(CUSTOM_DP)
            fun takeCustom(): Pair<MediaTarget, Int>? = custom.removeFirstOrNull()?.let { MediaTarget.Custom(it.action) to small }

            val before = if (info.canPrevious || info.reservePrevious) MediaTarget.Previous to skip else takeCustom()
            val after = if (info.canNext || info.reserveNext) MediaTarget.Next to skip else takeCustom()
            val outerLeft = takeCustom()
            val outerRight = takeCustom()
            outerLeft?.let { slots += it }
            before?.let { slots += it }
            slots += MediaTarget.PlayPause to play
            after?.let { slots += it }
            outerRight?.let { slots += it }

            var gap = px(CONTROL_GAP_DP)
            fun total() = slots.sumOf { it.second } + gap * (slots.size - 1)
            // On a narrow column: tighter gaps, then without the outer custom actions, then tighter still.
            if (total() > width) gap = px(8f)
            if (total() > width && slots.size > 3 && outerLeft != null && outerRight != null) {
                slots.removeAt(slots.lastIndex)
                slots.removeAt(0)
            }
            if (total() > width) gap = px(4f)
            var x = left + ((width - total()) / 2).coerceAtLeast(0)
            return slots.map { (target, size) ->
                MediaButton(target, PixelRect(x, top + (play - size) / 2, size, size)).also { x += size + gap }
            }
        }

        /** The browse view's (or search's) items as rows, tiles and group headings. */
        private fun items(body: PixelRect, items: List<BrowseItem>) {
            val side = px(CONTENT_PADDING_DP)
            val listWidth = min(body.width - 2 * side, px(LIST_MAX_DP)).coerceAtLeast(1)
            val listLeft = body.left + (body.width - listWidth) / 2
            val gridWidth = (body.width - 2 * side).coerceAtLeast(1)
            val gridLeft = body.left + side
            val gap = px(TILE_GAP_DP)
            val cols = columns(gridWidth, px(TILE_MIN_DP), gap)
            val tile = ((gridWidth - gap * (cols - 1)) / cols).coerceAtLeast(1)
            val playing = model.playback?.mediaId

            scrolled(body) { window ->
                var y = px(8f)
                var group: String? = null
                var i = 0
                while (i < items.size) {
                    val item = items[i]
                    if (item.group != null && item.group != group) {
                        if (i > 0) y += px(8f)
                        val height = px(GROUP_DP)
                        if (window.shows(y, height)) {
                            window.cells += MediaCell(CellKind.GROUP, window.rect(listLeft, y, listWidth, height), null, item.group)
                        }
                        y += height
                    }
                    group = item.group
                    if (!item.style.grid) {
                        val height = px(if (item.style.category) CATEGORY_ROW_DP else ROW_DP)
                        if (window.shows(y, height)) {
                            window.cells += cell(CellKind.ROW, window.rect(listLeft, y, listWidth, height), item, playing)
                        }
                        y += height
                        i++
                        continue
                    }
                    // A run of grid items in the same group.
                    var end = i
                    while (end < items.size && items[end].style.grid && items[end].group == item.group) end++
                    y += px(4f)
                    while (i < end) {
                        val lineEnd = min(i + cols, end)
                        var height = 0
                        for (k in i until lineEnd) height = max(height, tileHeight(items[k], tile))
                        if (window.shows(y, height)) {
                            for (k in i until lineEnd) {
                                val own = tileHeight(items[k], tile)
                                if (!window.shows(y, own)) continue
                                val rect = window.rect(gridLeft + (k - i) * (tile + gap), y, tile, own)
                                window.cells += cell(CellKind.TILE, rect, items[k], playing)
                            }
                        }
                        y += height + gap
                        i = lineEnd
                    }
                }
                y + px(16f)
            }
        }

        private fun tileHeight(item: BrowseItem, tile: Int): Int =
            if (item.style.category) px(CATEGORY_TILE_DP) else tile + px(TILE_TEXT_DP)

        private fun cell(kind: CellKind, rect: PixelRect, item: BrowseItem, playing: String?) = MediaCell(
            kind = kind,
            rect = rect,
            target = MediaTarget.Item(item),
            title = item.title,
            subtitle = item.subtitle,
            art = item.art,
            item = item,
            current = playing != null && item.playable && !item.browsable && item.id == playing,
        )

        private fun queue(body: PixelRect) {
            val side = px(CONTENT_PADDING_DP)
            val width = min(body.width - 2 * side, px(LIST_MAX_DP)).coerceAtLeast(1)
            val left = body.left + (body.width - width) / 2
            val height = px(QUEUE_ROW_DP)
            val active = model.playback?.activeQueueId
            scrolled(body) { window ->
                var y = px(8f)
                for (entry in model.queue) {
                    if (window.shows(y, height)) {
                        window.cells += MediaCell(
                            CellKind.QUEUE_ROW,
                            window.rect(left, y, width, height),
                            MediaTarget.QueueItem(entry.id),
                            entry.title,
                            entry.subtitle,
                            entry.art,
                            current = entry.id == active,
                        )
                    }
                    y += height
                }
                y + px(16f)
            }
        }

        private fun apps(body: PixelRect) {
            val side = px(CONTENT_PADDING_DP)
            val width = (body.width - 2 * side).coerceAtLeast(1)
            val gap = px(TILE_GAP_DP)
            val cols = columns(width, px(APP_TILE_MIN_DP), gap)
            val tile = ((width - gap * (cols - 1)) / cols).coerceAtLeast(1)
            val height = px(APP_TILE_DP)
            scrolled(body) { window ->
                var y = px(12f)
                model.apps.chunked(cols).forEach { line ->
                    if (window.shows(y, height)) {
                        line.forEachIndexed { k, app ->
                            window.cells += MediaCell(
                                CellKind.APP_TILE,
                                window.rect(body.left + side + k * (tile + gap), y, tile, height),
                                MediaTarget.App(app.packageName),
                                app.label,
                                art = app.icon,
                                current = app.packageName == model.app?.packageName,
                            )
                        }
                    }
                    y += height + gap
                }
                y + px(8f)
            }
        }

        /**
         * Fills [body] with a list or grid. [place] goes down it from 0,
         * making cells only for what the window shows, so dragging a long
         * list costs little, and returns the full height. That height is what
         * limits the scroll, so in the rare case that the scroll was past the
         * end, it runs again from there.
         */
        private fun scrolled(body: PixelRect, place: (Window) -> Int) {
            content = body
            var window = Window(body, model.scroll.coerceAtLeast(0))
            maxScroll = max(0, place(window) - body.height)
            if (window.scroll > maxScroll) {
                window = Window(body, maxScroll)
                place(window)
            }
            scroll = window.scroll
            cells = window.cells
        }
    }

    /** What's on screen of a list in [area] scrolled by [scroll] pixels, and the [cells] made for it. */
    private class Window(private val area: PixelRect, val scroll: Int) {
        val cells = mutableListOf<MediaCell>()

        /** Whether something [height] tall at [y] in the list is at least partly on screen. */
        fun shows(y: Int, height: Int): Boolean = y - scroll + height > 0 && y - scroll < area.height

        /** Where something at [y] in the list goes on screen. */
        fun rect(left: Int, y: Int, width: Int, height: Int) = PixelRect(left, area.top + y - scroll, width, height)
    }
}
