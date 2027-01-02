package ca.gureet.rustauto.template

import ca.gureet.rustauto.compositor.PixelRect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Measures text for the layout: the width in pixels of [text] at [sizePx]. */
fun interface TextMeasure {
    fun width(text: String, sizePx: Float): Float
}

/** What the driver has done on the current screen; starts over on a new screen. */
data class TemplateState(
    /** How far the list is scrolled, in pixels. */
    val scroll: Int = 0,
    /** The keyboard is open (search screens). */
    val keyboard: Boolean = false,
    /** What's typed in the search box. */
    val query: String = "",
    /** The keyboard shows numbers and symbols instead of letters. */
    val numbers: Boolean = false,
    /** The row the driver picked in a selectable list, until the app confirms it. */
    val selected: Int? = null,
    /** The arrows that move the map are out. */
    val panPad: Boolean = false,
)

/** A button drawn at [rect]; [showTitle] is false when only its icon fits. */
data class ButtonSlot(val action: ScreenAction, val rect: PixelRect, val showTitle: Boolean)

/** A list row drawn at [rect], in screen pixels after scrolling; [tappable] when a tap does something. */
data class RowSlot(val row: ScreenRow, val rect: PixelRect, val tappable: Boolean)

/** The arrows that move the map, in a cross on a card of their own beside the map buttons. */
data class PanPad(val rect: PixelRect, val arrows: List<PanArrow>)

data class PanArrow(val direction: PanDirection, val rect: PixelRect)

data class HeaderSlots(
    val rect: PixelRect,
    val start: ButtonSlot?,
    /** Where the title goes, or null when there's none (or the search box takes its place). */
    val title: PixelRect?,
    val end: List<ButtonSlot>,
)

/** Something on a template that takes taps. */
sealed interface TemplateTarget {
    data class Button(val action: ScreenAction) : TemplateTarget

    data class Row(val row: ScreenRow) : TemplateTarget

    data object SearchBox : TemplateTarget

    data class KeyTarget(val key: Key) : TemplateTarget

    /** An arrow of the [PanPad]. It works while it's held, not when it's tapped. */
    data class Pan(val direction: PanDirection) : TemplateTarget

    /** A card or panel with nothing tappable under the finger: the touch isn't for the map. */
    data object Surface : TemplateTarget
}

/**
 * Where a car app's screen ([CarScreen]) goes on the car screen, in pixels of
 * the visible area, inside [area]: the part of rustauto's dashboard that
 * shows the map.
 *
 * Follows Android Auto's layout for each kind of template, as floating
 * widget cards 12 dp from the map's edges and from rustauto's own cards:
 *
 * - [ScreenKind.MAP]: with no turn card, the action strip becomes a card in
 *   the map's top-left corner (the design's search card): the app's Search
 *   action as a search box, and its other actions as chips under it. While
 *   navigating, the strip's icons (Vela's volume) join the map buttons'
 *   pill, its End button goes on the trip card ([ButtonRules.isEnd]), and any
 *   titled actions are pills in the top-right corner. The map buttons are
 *   one vertical pill in the bottom-right corner, the app's re-centre
 *   nearest the corner. rustauto adds zoom in and out where the app has none
 *   ([ButtonRules.lacksZoom]), and a button for the arrows that move the map
 *   ([PanPad]), for car screens that can't pinch.
 * - [ScreenKind.MAP_WITH_CARD]: a card on the left of the map with the app's
 *   header, its list and its buttons (a place list, a route preview), and
 *   the strip and map buttons beside it on the right. The card is reported
 *   to the app as covered, so the map centres beside it.
 * - [ScreenKind.FULL]: a panel card over the whole map with the header
 *   (back, title, the action strip at its end), the list or message, and the
 *   buttons. Search screens put a search box in the header and open
 *   rustauto's keyboard ([Keyboard]) at the bottom.
 *
 * Lists scroll by dragging and glide after a flick. Sizes are in dp scaled
 * by the head unit's dpi and the dashboard's UI scale, like the rest of the
 * dashboard. On a small map
 * (split screen on an 800x480 head unit) the card and its contents shrink
 * to [COMPACT_MIN] of that, and the card is only as tall as its contents,
 * so the map keeps most of its room.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
data class TemplateLayout(
    val area: PixelRect,
    /** Pixels per dp. */
    val density: Float,
    /** The dashboard's UI scale (1 on an 800x480 dp screen, more on big ones). */
    val scale: Float,
    /**
     * The scale of what's inside the card or panel (header, rows, buttons):
     * [scale], or less on a small map so the card leaves room for it.
     */
    val contentScale: Float,
    val kind: ScreenKind,
    /** The opaque panel card behind a full-screen template. */
    val panel: PixelRect?,
    /** The card over the map's left side. */
    val card: PixelRect?,
    /** The search card holding the action strip on a map screen with no turn card; [strip] is its chips. */
    val actionCard: PixelRect? = null,
    /** The app's Search action, drawn as a search box at the top of [actionCard]. */
    val searchAction: ButtonSlot? = null,
    /** The words in that search box ("Search Vela Maps"). */
    val searchHint: String? = null,
    /** The pill card holding the map buttons. */
    val mapPill: PixelRect? = null,
    /** The arrows that move the map, while they're out. */
    val panPad: PanPad? = null,
    /** The pill card holding the strip's icons when they're stacked down the right side. */
    val stripPill: PixelRect? = null,
    val header: HeaderSlots?,
    val searchBox: PixelRect?,
    /** Where the rows, the message or the loading spinner go; rows are clipped to it. */
    val content: PixelRect?,
    val rows: List<RowSlot>,
    val scroll: Int,
    val maxScroll: Int,
    /** The selected row of a selectable list. */
    val selected: Int?,
    val buttons: List<ButtonSlot>,
    val strip: List<ButtonSlot>,
    val mapStrip: List<ButtonSlot>,
    val keyboard: PixelRect?,
    val keys: List<KeyRect>,
    val toast: PixelRect?,
) {
    /** [value] dp in pixels. */
    fun px(value: Float): Float = value * density * scale

    /** The same layout with [scale] set to [contentScale], for painting the card's contents. */
    fun forContent(): TemplateLayout = if (contentScale == scale) this else copy(scale = contentScale)

    /** The part of the map this screen covers with content, for the app's visible area. */
    val covered: PixelRect? get() = card ?: actionCard

    /** The tappable thing under ([x], [y]), [TemplateTarget.Surface] for a card or panel, or null for the map. */
    fun hitTest(x: Int, y: Int): TemplateTarget? {
        keys.firstOrNull { it.rect.contains(x, y) }?.let { return TemplateTarget.KeyTarget(it.key) }
        keyboard?.let { if (it.contains(x, y)) return TemplateTarget.Surface }
        val header = header
        if (header != null && header.rect.contains(x, y)) {
            val buttons = listOfNotNull(header.start) + header.end
            PixelRect.nearest(buttons, x, y, 0) { it.rect }?.let { return TemplateTarget.Button(it.action) }
            searchBox?.let { if (it.contains(x, y)) return TemplateTarget.SearchBox }
            return TemplateTarget.Surface
        }
        PixelRect.nearest(buttons, x, y, 0) { it.rect }?.let { return TemplateTarget.Button(it.action) }
        val slop = px(TOUCH_SLOP_DP).roundToInt()
        PixelRect.nearest(listOfNotNull(searchAction) + strip + mapStrip, x, y, slop) { it.rect }?.let { return TemplateTarget.Button(it.action) }
        val content = content
        if (content != null && content.contains(x, y)) {
            rows.firstOrNull { it.rect.contains(x, y) }?.let { slot ->
                return if (slot.tappable) TemplateTarget.Row(slot.row) else TemplateTarget.Surface
            }
        }
        panPad?.let { pad ->
            if (pad.rect.contains(x, y)) {
                return PixelRect.nearest(pad.arrows, x, y, slop) { it.rect }?.let { TemplateTarget.Pan(it.direction) } ?: TemplateTarget.Surface
            }
        }
        for (surface in listOfNotNull(panel, card, actionCard, mapPill, stripPill)) {
            if (surface.contains(x, y)) return TemplateTarget.Surface
        }
        return null
    }

    /** Whether a drag at ([x], [y]) scrolls the list. */
    fun scrollsAt(x: Int, y: Int): Boolean {
        val content = content ?: return false
        return maxScroll > 0 && content.contains(x, y)
    }

    /** The app's indexes of the rows on screen now, start inclusive and end exclusive, or null. */
    fun visibleRange(): Pair<Int, Int>? {
        val content = content ?: return null
        val shown = rows.filter { !it.row.section && it.rect.bottom > content.top && it.rect.top < content.bottom }
        if (shown.isEmpty()) return null
        return shown.minOf { it.row.index } to shown.maxOf { it.row.index } + 1
    }

    companion object {
        /** Between the widgets, and between them and the screen's edges. */
        const val MARGIN_DP = 12f
        const val TOUCH_SLOP_DP = 8f

        const val MAP_BUTTON_DP = 56f

        /** The least a map button shrinks to, without the UI scale, before one of them goes. */
        const val MAP_BUTTON_MIN_DP = 48f
        const val STRIP_GAP_DP = 8f
        const val PILL_PADDING_DP = 16f
        const val PILL_ICON_DP = 24f
        const val PILL_ICON_GAP_DP = 8f
        const val PILL_TEXT_DP = 18f
        const val PILL_MAX_DP = 220f

        private val ZOOM = listOf(ScreenAction(ActionKind.ZOOM_IN), ScreenAction(ActionKind.ZOOM_OUT))
        private val MOVE = ScreenAction(ActionKind.MOVE)

        /** Android Auto shows at most four actions in a strip. */
        const val MAX_STRIP_ACTIONS = 4

        /** The search card: its width, padding, search box and chips. */
        const val SEARCH_CARD_DP = 300f
        const val SEARCH_CARD_PADDING_DP = 8f
        const val SEARCH_BOX_DP = 56f
        const val CHIP_DP = 48f
        const val CHIP_PADDING_DP = 12f
        const val CHIP_ICON_DP = 20f
        const val CHIP_ICON_GAP_DP = 6f
        const val CHIP_TEXT_DP = 16f

        const val CARD_FRACTION = 0.42f
        const val CARD_MIN_DP = 250f
        const val CARD_MAX_DP = 400f
        const val CARD_NARROWEST_DP = 180f

        /** The least room the card's body takes while loading or showing a message. */
        const val CARD_BODY_MIN_DP = 120f
        const val CARD_MESSAGE_DP = 200f

        /**
         * A map narrower or shorter than this (in dp, before the UI scale)
         * gets a smaller card: split screen on an 800x480 head unit is about
         * 470 dp wide.
         */
        const val COMPACT_WIDTH_DP = 640f
        const val COMPACT_HEIGHT_DP = 440f

        /** The smallest the card's contents get, relative to the UI scale. */
        const val COMPACT_MIN = 0.85f

        const val CARD_HEADER_DP = 56f
        const val FULL_HEADER_DP = 64f
        const val HEADER_PADDING_DP = 8f
        const val HEADER_BUTTON_DP = 48f
        const val HEADER_TEXT_DP = 22f

        const val CONTENT_MAX_DP = 760f
        const val ROW_PADDING_DP = 16f
        const val ROW_VERTICAL_PADDING_DP = 10f
        const val ROW_MIN_DP = 64f
        const val ROW_LARGE_MIN_DP = 76f
        const val ROW_TITLE_LINE_DP = 26f
        const val ROW_TEXT_LINE_DP = 20f
        const val ROW_TITLE_TEXT_DP = 20f
        const val ROW_TEXT_DP = 16f
        const val MAX_ROW_TEXTS = 2
        const val SECTION_DP = 40f

        const val IMAGE_ICON_DP = 32f
        const val IMAGE_SMALL_DP = 40f
        const val IMAGE_LARGE_DP = 56f
        const val IMAGE_GAP_DP = 16f

        const val BOTTOM_BUTTON_DP = 56f
        const val BOTTOM_BUTTON_MAX_DP = 320f

        const val TOAST_HEIGHT_DP = 48f
        const val TOAST_PADDING_DP = 24f
        const val TOAST_TEXT_DP = 16f
        const val TOAST_LIFT_DP = 24f

        /** Pixel size of a row's image. */
        fun imageDp(size: RowImageSize): Float = when (size) {
            RowImageSize.ICON -> IMAGE_ICON_DP
            RowImageSize.SMALL -> IMAGE_SMALL_DP
            RowImageSize.LARGE -> IMAGE_LARGE_DP
        }

        /** A choice in a route preview's list: drawn with its time large ([RouteInfo]). */
        fun isRouteRow(list: ScreenList?, row: ScreenRow): Boolean = list?.selectable == true && row.route != null

        /** Whether a row leaves room for an image at its start. */
        fun hasImage(row: ScreenRow): Boolean = row.image != null || row.marker != null

        /** A list screen that fits in a card beside the map (Saved, Settings): no search box, keyboard or message. */
        fun compactList(screen: CarScreen): Boolean =
            screen.kind == ScreenKind.FULL && screen.search == null && screen.message == null &&
                screen.list?.rows?.isNotEmpty() == true

        /**
         * How much smaller than the UI scale a card's contents are drawn on a
         * map [area] at [density] pixels per dp: 1 on a map of at least
         * [COMPACT_WIDTH_DP] x [COMPACT_HEIGHT_DP], down to [COMPACT_MIN] on a
         * smaller one. Plain dp, so a big screen's UI scale isn't undone.
         */
        fun compactFactor(area: PixelRect, density: Float): Float {
            if (density <= 0f) return 1f
            val wide = area.width / density / COMPACT_WIDTH_DP
            val tall = area.height / density / COMPACT_HEIGHT_DP
            return min(wide, tall).coerceIn(COMPACT_MIN, 1f)
        }

        /**
         * Lays out [screen] in [area] at [density] pixels per dp and UI
         * [scale]. [obstacles] are rustauto's own cards over the map (the
         * turn card, the mini player), which the strips and the card keep
         * clear of. [toast] is the app's toast text, if one is showing.
         * [appName] goes in the search card's box ("Search Vela Maps").
         * [rules] say which of the app's buttons are Search and End, and
         * which map buttons it lacks.
         */
        fun compute(
            screen: CarScreen,
            area: PixelRect,
            density: Float,
            scale: Float,
            obstacles: List<PixelRect>,
            state: TemplateState,
            measure: TextMeasure,
            toast: String? = null,
            appName: String? = null,
            endInCard: Boolean = false,
            rules: ButtonRules = ButtonRules.NONE,
        ): TemplateLayout {
            val d = density.coerceAtLeast(0.1f)
            val s = scale.coerceAtLeast(0.1f)
            // Full screens have the whole map; only a card beside the map shrinks.
            val content = if (screen.kind == ScreenKind.MAP_WITH_CARD) s * compactFactor(area, d) else s
            val b = Builder(screen, area, d, s, content, obstacles, state, measure, appName, endInCard, rules)
            when (screen.kind) {
                ScreenKind.FULL -> if (compactList(screen)) b.mapWithCard() else b.full()
                ScreenKind.MAP_WITH_CARD -> b.mapWithCard()
                ScreenKind.MAP -> b.map()
            }
            return b.build(toast)
        }
    }

    /** Builds one layout; kept separate so each kind of template reads top to bottom. */
    private class Builder(
        val screen: CarScreen,
        val area: PixelRect,
        val density: Float,
        val scale: Float,
        val contentScale: Float,
        val obstacles: List<PixelRect>,
        val state: TemplateState,
        val measure: TextMeasure,
        val appName: String?,
        /** The trip card draws the app's End button ([ButtonRules.isEnd]), so it's left out here. */
        val endInCard: Boolean,
        val rules: ButtonRules,
    ) {
        var panel: PixelRect? = null
        var card: PixelRect? = null
        var actionCard: PixelRect? = null
        var searchAction: ButtonSlot? = null
        var searchHint: String? = null
        var mapPill: PixelRect? = null
        var panPad: PanPad? = null
        var stripPill: PixelRect? = null
        var header: HeaderSlots? = null
        var searchBox: PixelRect? = null
        var content: PixelRect? = null
        var rows: List<RowSlot> = emptyList()
        var scroll = 0
        var maxScroll = 0
        var buttons: List<ButtonSlot> = emptyList()
        var strip: List<ButtonSlot> = emptyList()
        var mapStrip: List<ButtonSlot> = emptyList()
        var keyboard: PixelRect? = null
        var keys: List<KeyRect> = emptyList()

        val margin = px(MARGIN_DP)
        val button = px(MAP_BUTTON_DP)
        val gap = px(STRIP_GAP_DP)

        fun px(dp: Float): Int = (dp * density * scale).roundToInt()

        /** [dp] in pixels at the card's (or panel's) [contentScale]. */
        fun cpx(dp: Float): Int = (dp * density * contentScale).roundToInt()

        fun build(toast: String?): TemplateLayout = TemplateLayout(
            area = area,
            density = density,
            scale = scale,
            contentScale = contentScale,
            kind = screen.kind,
            panel = panel,
            card = card,
            actionCard = actionCard,
            searchAction = searchAction,
            searchHint = searchHint,
            mapPill = mapPill,
            panPad = panPad,
            stripPill = stripPill,
            header = header,
            searchBox = searchBox,
            content = content,
            rows = rows,
            scroll = scroll,
            maxScroll = maxScroll,
            selected = screen.list?.takeIf { it.selectable }?.let { state.selected ?: it.selected },
            buttons = buttons,
            strip = strip,
            mapStrip = mapStrip,
            keyboard = keyboard,
            keys = keys,
            toast = toast?.takeIf { it.isNotBlank() }?.let { toastRect(it) },
        )

        /** Lists, search, messages: a panel over the whole map. */
        fun full() {
            val frame = PixelRect(
                area.left + margin,
                area.top + margin,
                (area.width - 2 * margin).coerceAtLeast(1),
                (area.height - 2 * margin).coerceAtLeast(1),
            )
            panel = frame
            val columnWidth = min(frame.width, px(CONTENT_MAX_DP)).coerceAtLeast(1)
            val column = PixelRect(frame.left + (frame.width - columnWidth) / 2, frame.top, columnWidth, frame.height)
            val headerHeight = px(FULL_HEADER_DP).coerceAtMost(frame.height / 3).coerceAtLeast(1)
            val search = screen.search
            header = header(
                PixelRect(column.left, column.top, column.width, headerHeight),
                screen.header,
                screen.header?.end.orEmpty() + screen.actions,
                search = search != null,
            )

            var bottom = frame.bottom
            if (search != null && state.keyboard) {
                // Inset so the corner keys stay inside the panel's rounded corners.
                val height = Keyboard.height(frame.height - headerHeight - margin, density, scale)
                val kb = PixelRect(frame.left + margin, frame.bottom - margin - height, (frame.width - 2 * margin).coerceAtLeast(1), height)
                keyboard = kb
                keys = Keyboard.keys(kb, state.numbers, density, scale)
                bottom = kb.top
            }
            bottom = bottomButtons(column, bottom, inset = margin)
            val top = column.top + headerHeight
            val body = PixelRect(column.left, top, column.width, (bottom - top).coerceAtLeast(0))
            content = body
            rows(body)
        }

        /**
         * Place lists and route previews: a card on the map's left, as tall
         * as its contents, and the strips on its right.
         */
        fun mapWithCard() {
            val inset = cpx(MARGIN_DP)
            val narrowest = min(cpx(CARD_NARROWEST_DP), area.width - 2 * margin)
            val width = (area.width * CARD_FRACTION).roundToInt()
                .coerceIn(cpx(CARD_MIN_DP), cpx(CARD_MAX_DP))
                .coerceAtMost(area.width - 2 * margin - (button + margin))
                .coerceAtLeast(narrowest.coerceAtLeast(1))
            val left = area.left + margin
            val top = area.top + margin
            // Keep clear of a mini player below the card on the same side.
            val below = obstacles.filter { it.left < left + width && it.right > left && it.top > top + px(120f) }
            val maxBottom = (below.minOfOrNull { it.top - margin } ?: (area.bottom - margin)).coerceAtLeast(top + 1)

            // The app's home list (its icon, not Back, in the header) with a Search action: the
            // design's search box in place of the title, as on the plain map's search card.
            val search = screen.actions.firstOrNull { it.drawable && it.kind == ActionKind.CUSTOM && rules.isSearch(it) }
                ?.takeIf { screen.header?.start?.kind == ActionKind.APP_ICON }
            val h = if (search != null) null else screen.header
            val searchHeight = if (search != null) cpx(SEARCH_BOX_DP) + 2 * cpx(SEARCH_CARD_PADDING_DP) else 0
            val headerHeight = if (h == null) searchHeight else cpx(CARD_HEADER_DP).coerceAtMost((maxBottom - top) / 3).coerceAtLeast(1)
            val buttonsHeight = if (screen.buttons.any { it.drawable }) cpx(BOTTOM_BUTTON_DP) + 2 * inset else 0
            val wanted = headerHeight + bodyHeight() + buttonsHeight
            val c = PixelRect(left, top, width, wanted.coerceIn(1, maxBottom - top))
            card = c

            var bodyTop = c.top
            if (search != null) {
                val pad = cpx(SEARCH_CARD_PADDING_DP)
                searchAction = ButtonSlot(search, PixelRect(c.left + pad, c.top + pad, (c.width - 2 * pad).coerceAtLeast(1), cpx(SEARCH_BOX_DP)), showTitle = true)
                searchHint = if (appName.isNullOrBlank()) search.title ?: "Search" else "Search $appName"
                bodyTop = c.top + headerHeight
            } else if (h != null) {
                val headerRect = PixelRect(c.left, c.top, c.width, headerHeight)
                header = header(headerRect, h, h.end, search = false)
                bodyTop = headerRect.bottom
            }
            val bodyBottom = bottomButtons(c, c.bottom, inset = inset)
            val body = PixelRect(c.left, bodyTop, c.width, (bodyBottom - bodyTop).coerceAtLeast(0))
            content = body
            rows(body)
            strips(leftLimit = c.right + margin, exclude = search, onePill = true)
        }

        /** How tall the card's body wants to be: its rows, or room for a spinner or message. */
        fun bodyHeight(): Int {
            val list = screen.list
            return when {
                screen.loading -> cpx(CARD_BODY_MIN_DP)
                list != null && list.rows.isNotEmpty() -> list.rows.sumOf { rowHeight(it) }
                screen.message != null -> cpx(CARD_MESSAGE_DP)
                else -> cpx(CARD_BODY_MIN_DP)
            }
        }

        /**
         * The navigation template: the search card in the top-left corner
         * when there's no turn card there, else the strip in the top right;
         * the map buttons in the top right either way.
         */
        fun map() {
            val band = PixelRect(area.left, area.top, area.width, margin + button + margin)
            val inBand = obstacles.filter { it.top < band.bottom && it.bottom > band.top }
            // With the trip card's End showing it's a drive, even before the first turn.
            if (inBand.isEmpty() && !endInCard && searchCard()) {
                mapButtons(area.top + margin)
                return
            }
            // Navigating: the strip's icon buttons (Vela's volume) join the map buttons' pill,
            // and its titled ones (a faster route, Done) stay in the top-right corner.
            val leftLimit = inBand.maxOfOrNull { it.right + margin } ?: (area.left + margin)
            strips(leftLimit)
        }

        /**
         * The action strip as a card in the map's top-left corner: the
         * Search action as a search box, the others as chips under it
         * (titled if they all fit, else icons). False when there's nothing
         * to put in it.
         */
        fun searchCard(): Boolean {
            val actions = screen.actions.filter { it.drawable && it.kind == ActionKind.CUSTOM }.take(MAX_STRIP_ACTIONS)
            if (actions.isEmpty()) return false
            val search = actions.firstOrNull { rules.isSearch(it) }
            val chips = actions.filter { it !== search }
            val left = area.left + margin
            val top = area.top + margin
            val width = px(SEARCH_CARD_DP)
                .coerceAtMost(area.width - 3 * margin - button)
                .coerceAtLeast(1)
            val pad = px(SEARCH_CARD_PADDING_DP)
            val inner = (width - 2 * pad).coerceAtLeast(1)
            var y = top + pad
            if (search != null) {
                val box = PixelRect(left + pad, y, inner, px(SEARCH_BOX_DP))
                searchAction = ButtonSlot(search, box, showTitle = true)
                searchHint = if (appName.isNullOrBlank() || !search.title.equals("Search", ignoreCase = true)) {
                    search.title
                } else {
                    "Search $appName"
                }
                y = box.bottom + px(STRIP_GAP_DP)
            }
            if (chips.isNotEmpty()) {
                val height = px(CHIP_DP)
                val titled = chips.map { chipWidth(it, withTitle = true) }
                val icons = chips.map { chipWidth(it, withTitle = false) }
                fun total(widths: List<Int>) = widths.sum() + (widths.size - 1) * gap
                val withTitles = total(titled) <= inner
                val widths = if (withTitles) titled else icons
                var x = left + pad
                strip = chips.mapIndexedNotNull { i, action ->
                    if (x + widths[i] > left + pad + inner) return@mapIndexedNotNull null
                    val showTitle = !action.title.isNullOrEmpty() && (withTitles || action.icon == null)
                    ButtonSlot(action, PixelRect(x, y, widths[i], height), showTitle).also { x += widths[i] + gap }
                }
                y += height + px(STRIP_GAP_DP)
            }
            val bottom = y - px(STRIP_GAP_DP) + pad
            actionCard = PixelRect(left, top, width, bottom - top)
            return true
        }

        /** A chip's width: a pill with its icon and title, or a circle for the icon alone. */
        fun chipWidth(action: ScreenAction, withTitle: Boolean): Int {
            val round = px(CHIP_DP)
            val title = action.title
            if (title.isNullOrEmpty() || (!withTitle && action.icon != null)) return round
            val icon = if (action.icon != null) px(CHIP_ICON_DP) + px(CHIP_ICON_GAP_DP) else 0
            val text = measure.width(title, px(CHIP_TEXT_DP).toFloat()).roundToInt()
            return (2 * px(CHIP_PADDING_DP) + icon + text).coerceIn(round, px(PILL_MAX_DP))
        }

        /**
         * The header: start button, title (or the search box), end buttons
         * right to left.
         */
        fun header(rect: PixelRect, h: ScreenHeader?, endActions: List<ScreenAction>, search: Boolean): HeaderSlots {
            val pad = cpx(HEADER_PADDING_DP)
            val size = cpx(HEADER_BUTTON_DP).coerceAtMost(rect.height)
            val cy = rect.top + (rect.height - size) / 2
            val start = h?.start?.takeIf { it.drawable }?.let {
                ButtonSlot(it, PixelRect(rect.left + pad, cy, size, size), showTitle = false)
            }
            var right = rect.right - pad
            val end = mutableListOf<ButtonSlot>()
            val startRight = start?.rect?.right ?: (rect.left + pad)
            for (action in endActions.filter { it.drawable && it.kind != ActionKind.PAN }.take(MAX_STRIP_ACTIONS)) {
                val titled = !action.title.isNullOrEmpty()
                val width = if (titled) pillWidth(action, withTitle = true, content = true) else size
                if (right - width < startRight + cpx(96f)) break
                end += ButtonSlot(action, PixelRect(right - width, cy, width, size), showTitle = titled)
                right -= width + cpx(STRIP_GAP_DP)
            }
            val textLeft = startRight + pad
            val middle = PixelRect(textLeft, rect.top, (right - textLeft).coerceAtLeast(0), rect.height)
            return if (search) {
                val box = PixelRect(middle.left, cy, middle.width, size)
                searchBox = box
                HeaderSlots(rect, start, null, end.reversed())
            } else {
                HeaderSlots(rect, start, middle.takeIf { !h?.title.isNullOrEmpty() }, end.reversed())
            }
        }

        /**
         * Puts the screen's big buttons in a row at the bottom of [frame],
         * above [bottom], and returns where the content above them ends.
         */
        fun bottomButtons(frame: PixelRect, bottom: Int, inset: Int): Int {
            val actions = screen.buttons.filter { it.drawable }.take(MAX_STRIP_ACTIONS)
            if (actions.isEmpty()) return bottom
            val height = cpx(BOTTOM_BUTTON_DP)
            val gap = cpx(STRIP_GAP_DP)
            val top = bottom - inset - height
            val available = frame.width - 2 * inset
            val each = ((available - (actions.size - 1) * gap) / actions.size)
                .coerceAtMost(cpx(BOTTOM_BUTTON_MAX_DP)).coerceAtLeast(1)
            val total = actions.size * each + (actions.size - 1) * gap
            var x = frame.left + (frame.width - total) / 2
            buttons = actions.map { action ->
                ButtonSlot(action, PixelRect(x, top, each, height), showTitle = true).also { x += each + gap }
            }
            return top - inset
        }

        /** Stacks the rows in [body], scrolled by the state's offset. */
        fun rows(body: PixelRect) {
            val list = screen.list ?: return
            if (screen.loading) return
            var y = 0
            val placed = mutableListOf<Pair<ScreenRow, Pair<Int, Int>>>()
            for (row in list.rows) {
                val h = rowHeight(row)
                placed += row to (y to h)
                y += h
            }
            maxScroll = (y - body.height).coerceAtLeast(0)
            scroll = state.scroll.coerceIn(0, maxScroll)
            rows = placed.map { (row, pos) ->
                RowSlot(row, PixelRect(body.left, body.top + pos.first - scroll, body.width, pos.second), row.tappable(list))
            }
        }

        fun rowHeight(row: ScreenRow): Int {
            if (row.section) return cpx(SECTION_DP)
            // A route choice is its time and one line under it.
            val lines = if (isRouteRow(screen.list, row)) 1 else min(row.texts.size, MAX_ROW_TEXTS)
            val wanted = 2 * cpx(ROW_VERTICAL_PADDING_DP) + cpx(ROW_TITLE_LINE_DP) + lines * cpx(ROW_TEXT_LINE_DP)
            val min = if (row.image != null && row.imageSize == RowImageSize.LARGE) ROW_LARGE_MIN_DP else ROW_MIN_DP
            return max(wanted, cpx(min))
        }

        /**
         * The action strip and the map buttons. The strip goes in the map's
         * top-right corner, right of [leftLimit]; if it doesn't fit there
         * even without titles, its icons are stacked in a pill down the right
         * side instead. The map buttons go under it.
         */
        fun strips(leftLimit: Int, exclude: ScreenAction? = null, onePill: Boolean = false) {
            val all = screen.actions
                .filter { it.drawable && it.kind == ActionKind.CUSTOM && !(endInCard && rules.isEnd(it)) && it !== exclude }
                .take(MAX_STRIP_ACTIONS)
            val joins = screen.kind == ScreenKind.MAP
            val pillActions = if (joins) all.filter { it.title.isNullOrEmpty() && it.icon != null && !it.primary } else emptyList()
            val actions = all - pillActions.toSet()
            val right = area.right - margin
            val top = area.top + margin
            var stripBottom = top
            if (actions.isNotEmpty()) {
                val available = right - leftLimit
                val withTitles = actions.map { pillOrRound(it, withTitle = true) }
                val iconsOnly = actions.map { pillOrRound(it, withTitle = false) }
                fun total(widths: List<Int>) = widths.sum() + (widths.size - 1) * gap
                val titled = total(withTitles) <= available
                val horizontal = titled || total(iconsOnly) <= available
                val widths = if (titled) withTitles else iconsOnly
                // A title shows when there's room for titles, or when the action has no icon to show instead.
                fun showTitle(action: ScreenAction) = !action.title.isNullOrEmpty() && (titled || action.icon == null)
                strip = if (onePill && actions.all { it.title.isNullOrEmpty() && it.icon != null } &&
                    actions.size * button <= available
                ) {
                    // Icons only beside a card (Saved, Settings): one pill across the top, like the map buttons'.
                    var x = right - actions.size * button
                    actions.map { action ->
                        ButtonSlot(action, PixelRect(x, top, button, button), showTitle = false).also { x += button }
                    }.also { stripPill = PixelRect(right - actions.size * button, top, actions.size * button, button) }
                } else if (horizontal) {
                    var x = right - total(widths)
                    actions.mapIndexed { i, action ->
                        ButtonSlot(action, PixelRect(x, top, widths[i], button), showTitle(action)).also { x += widths[i] + gap }
                    }
                } else {
                    // One pill like the map buttons'; a title-only action keeps its own pill to the left.
                    var y = top
                    actions.mapIndexed { i, action ->
                        ButtonSlot(action, PixelRect(right - widths[i], y, widths[i], button), showTitle(action))
                            .also { y += button }
                    }.also { stripPill = PixelRect(right - button, top, button, y - top) }
                }
                stripBottom = strip.maxOf { it.rect.bottom }
            }

            mapButtons(if (strip.isEmpty()) top else stripBottom + margin, pillActions)
        }

        /**
         * The map buttons, one pill in the map's bottom-right corner (above
         * any of rustauto's cards there), no higher than [top]. From the
         * top: [extra] (the strip's icons while navigating), rustauto's zoom
         * in and out if the app has none, the app's own after its first, the
         * button for the arrows ([PanPad]), and the app's first (recentre)
         * nearest the corner. When they don't all fit they get a little
         * shorter, and then some go ([leastNeeded]).
         */
        fun mapButtons(top: Int, extra: List<ScreenAction> = emptyList()) {
            val mapActions = screen.mapActions.filter { it.drawable && it.kind == ActionKind.CUSTOM }.take(MAX_STRIP_ACTIONS)
            val onMap = screen.kind == ScreenKind.MAP
            val zoom = if (onMap && rules.lacksZoom(screen.mapActions)) ZOOM else emptyList()
            val right = area.right - margin
            val column = PixelRect(right - button, area.top, button, area.height)
            var bottom = area.bottom - margin
            var ceiling = top
            val middle = area.top + area.height / 2
            for (o in obstacles) {
                if (o.left >= column.right || o.right <= column.left) continue
                if (o.top > middle) bottom = min(bottom, o.top - margin) else ceiling = max(ceiling, o.bottom + margin)
            }
            val pad = if (onMap && rules.canMove && mapActions.isNotEmpty()) placePad(column.left - margin, bottom) else null
            val move = if (pad != null) listOf(MOVE) else emptyList()
            val stack = (extra + zoom + mapActions.drop(1) + move + mapActions.take(1)).toMutableList()

            val room = bottom - ceiling
            val least = (MAP_BUTTON_MIN_DP * density).roundToInt().coerceIn(1, button)
            for (group in leastNeeded(extra, zoom, mapActions, move)) {
                if (stack.size * least <= room) break
                stack.removeAll(group)
            }
            if (stack.isEmpty()) return
            val each = min(button, room / stack.size)
            val pillTop = bottom - stack.size * each
            mapPill = PixelRect(column.left, pillTop, button, stack.size * each)
            mapStrip = stack.mapIndexed { i, action ->
                ButtonSlot(action, PixelRect(column.left, pillTop + i * each, button, each), showTitle = false)
            }
            if (state.panPad && MOVE in stack) panPad = pad
        }

        /**
         * The map buttons in the order they go when there's no room for them
         * all: the arrows first, as a finger can drag the map, then the app's
         * from the top, then rustauto's zoom, both at once. Recentre is the
         * last but for End, which has nowhere else to be.
         */
        fun leastNeeded(
            extra: List<ScreenAction>,
            zoom: List<ScreenAction>,
            mapActions: List<ScreenAction>,
            move: List<ScreenAction>,
        ): List<List<ScreenAction>> {
            val end = extra.filter { rules.isEnd(it) }
            val apps = (extra - end.toSet() + mapActions.drop(1)).map { listOf(it) }
            return listOf(move) + apps + listOf(zoom, mapActions.take(1), end)
        }

        /**
         * The arrows' card, its bottom right corner at ([right], [bottom])
         * or above a card of rustauto's in the way; null where there's no
         * room for it.
         */
        fun placePad(right: Int, bottom: Int): PanPad? {
            val taken = obstacles + strip.map { it.rect }
            val least = (MAP_BUTTON_MIN_DP * density).roundToInt().coerceIn(1, button)
            for (size in listOf(button, least)) {
                val side = 3 * size
                var rect = PixelRect(right - side, bottom - side, side, side)
                taken.filter { it.top > area.top + area.height / 2 && it.overlaps(rect, margin) }.minOfOrNull { it.top }
                    ?.let { rect = rect.copy(top = it - margin - side) }
                if (rect.left < area.left + margin || rect.top < area.top + margin || taken.any { it.overlaps(rect) }) continue
                return PanPad(
                    rect,
                    PanDirection.entries.map { PanArrow(it, PixelRect(rect.left + (1 + it.dx) * size, rect.top + (1 + it.dy) * size, size, size)) },
                )
            }
            return null
        }

        /** A round button for an icon, or a pill for a title (with its icon, if any). */
        fun pillOrRound(action: ScreenAction, withTitle: Boolean): Int {
            val titled = !action.title.isNullOrEmpty()
            return when {
                titled && (withTitle || action.icon == null) -> pillWidth(action, withTitle = true)
                else -> button
            }
        }

        /** A pill's width; [content] for a pill in the card's header, at the card's scale. */
        fun pillWidth(action: ScreenAction, withTitle: Boolean, content: Boolean = false): Int {
            val size: (Float) -> Int = if (content) ::cpx else ::px
            val round = size(MAP_BUTTON_DP)
            val title = action.title
            if (!withTitle || title.isNullOrEmpty()) return round
            val icon = if (action.icon != null) size(PILL_ICON_DP) + size(PILL_ICON_GAP_DP) else 0
            val text = measure.width(title, size(PILL_TEXT_DP).toFloat()).roundToInt()
            return (2 * size(PILL_PADDING_DP) + icon + text).coerceIn(round, size(PILL_MAX_DP))
        }

        fun toastRect(text: String): PixelRect {
            val height = px(TOAST_HEIGHT_DP)
            val textWidth = measure.width(text, px(TOAST_TEXT_DP).toFloat()).roundToInt()
            val width = (textWidth + 2 * px(TOAST_PADDING_DP)).coerceAtMost(area.width - 2 * margin).coerceAtLeast(1)
            val bottom = (keyboard?.top ?: buttons.minOfOrNull { it.rect.top } ?: area.bottom) - px(TOAST_LIFT_DP)
            val toast = PixelRect(area.left + (area.width - width) / 2, (bottom - height).coerceAtLeast(area.top), width, height)
            // rustauto's cards are drawn over it, so it goes above the ones along the bottom.
            val under = obstacles.filter { it.top > area.top + area.height / 2 && it.overlaps(toast) }.minOfOrNull { it.top } ?: return toast
            return toast.copy(top = (under - margin - height).coerceAtLeast(area.top))
        }
    }
}
