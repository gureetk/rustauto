package ca.gureet.rustauto.dashboard

import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.overlay.OverlayLayout
import ca.gureet.rustauto.overlay.OverlayParts
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Where the floating mini player goes (a setting on the phone): in full
 * screen on a landscape screen, and on a portrait screen. The split-screen
 * panel is always on the right.
 */
enum class PlayerPosition {
    RIGHT,
    LEFT,

    /**
     * No mini player in full screen, for cars with their own media screen.
     * Split screen still shows the panel; on a portrait screen the mini player
     * goes on the right.
     */
    HIDDEN,
}

/** Split screen (map and music) or the map on its own. */
enum class DashboardMode { SPLIT, FULL }

/** Something on the car screen rustauto handles taps for. */
enum class Control {
    /** Rail: the navigation app, full screen. */
    MAPS,

    /** Rail: the media app full screen (Milestone 7), or back from it. */
    MUSIC,

    /** Rail: switch between split and full screen. */
    TOGGLE,

    /** Rail: show the car's own screen. */
    EXIT,
    PREVIOUS,
    PLAY_PAUSE,
    NEXT,

    /** The player's art and title (not its buttons): the media app full screen. */
    OPEN_PLAYER,
}

/** A tappable [control] drawn at [rect]. */
data class Hit(val control: Control, val rect: PixelRect)

/** Where the parts of the music player go. */
data class PlayerSlots(
    /** The panel (split screen) or the floating mini player. */
    val frame: PixelRect,
    /** True for the floating mini player. */
    val mini: Boolean,
    /** The app's name above the art; panel only. */
    val source: PixelRect?,
    /** Album art, if there's room. */
    val art: PixelRect?,
    /** Title and artist. */
    val text: PixelRect,
    /** Progress bar and times; panel only. */
    val progress: PixelRect?,
    val previous: PixelRect,
    val playPause: PixelRect,
    val next: PixelRect,
    /** How much bigger than its dp sizes the player is drawn ([DashboardLayout.uiScale]). */
    val scale: Float = 1f,
)

/**
 * The Milestone 4 car screen, in pixels of the visible area (the car app's
 * surface, origin at its top left):
 *
 * - a rail on the driver's side with the clock and buttons, down the left of a
 *   landscape screen or along the bottom of a portrait (or near-square) one;
 * - the map, which is the car app's surface showing through everything rustauto
 *   doesn't draw over;
 * - the navigation card in the map's top-left corner;
 * - the music player: a panel beside the map in split screen, or a floating
 *   mini player in a corner of the map (full screen on landscape, split screen
 *   on portrait).
 *
 * [clear] is the biggest rectangle of map that nothing covers. It goes to the
 * car app as its visible and stable area, so the vehicle and route stay in
 * view. Sizes are in dp scaled by the head unit's dpi. The player and the
 * navigation card also grow by [uiScale] on screens bigger than 800x480 dp,
 * so they keep in proportion on wide and large screens; the rail doesn't.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
data class DashboardLayout(
    val width: Int,
    val height: Int,
    /** Pixels per dp. */
    val density: Float,
    /** Rail along the bottom instead of down the left. */
    val portrait: Boolean,
    val mode: DashboardMode,
    /** How much the player and navigation card grow on this screen: 1 to [MAX_UI_SCALE]. */
    val uiScale: Float,
    val rail: PixelRect,
    /** Where the clock goes, inside [rail]. */
    val clock: PixelRect,
    val railButtons: List<Hit>,
    /** The part of the screen showing the map. */
    val map: PixelRect,
    /** The dark column behind the player panel (panel plus its margins), split landscape only. */
    val playerColumn: PixelRect?,
    val player: PlayerSlots?,
    val nav: OverlayLayout,
    /** The map nothing covers; sent to the car app as its visible and stable area. */
    val clear: PixelRect,
) {
    /** [value] dp in pixels. */
    fun px(value: Float): Float = value * density

    /** The buttons that take taps right now. */
    fun hits(withPlayer: Boolean): List<Hit> {
        val slots = player
        if (!withPlayer || slots == null) return railButtons
        return railButtons +
            Hit(Control.PREVIOUS, slots.previous) +
            Hit(Control.PLAY_PAUSE, slots.playPause) +
            Hit(Control.NEXT, slots.next)
    }

    /**
     * The control under ([x], [y]), allowing [TOUCH_SLOP_DP] around each
     * button for fingers on a bumpy road. The nearest button wins. Elsewhere
     * on the player (the split-screen panel, or the mini player when
     * [withPlayer]) is [Control.OPEN_PLAYER]. With [railOnly] (the media
     * screen covers the rest), only the rail's buttons count.
     */
    fun hitTest(x: Int, y: Int, withPlayer: Boolean, railOnly: Boolean = false): Control? {
        val slop = px(TOUCH_SLOP_DP).roundToInt()
        val button = hits(withPlayer && !railOnly)
            .filter { contains(it.rect, x, y, slop) }
            .minByOrNull { distanceToCentre(it.rect, x, y) }
            ?.control
        if (button != null || railOnly) return button
        val slots = player ?: return null
        val shown = !slots.mini || withPlayer
        return if (shown && contains(slots.frame, x, y, 0)) Control.OPEN_PLAYER else null
    }

    companion object {
        const val RAIL_DP = 76f
        const val RAIL_PORTRAIT_DP = 72f
        const val RAIL_BUTTON_DP = 56f
        const val RAIL_GAP_DP = 8f
        const val RAIL_PADDING_DP = 12f
        const val CLOCK_DP = 48f
        const val CLOCK_WIDTH_PORTRAIT_DP = 64f

        const val MARGIN_DP = 8f
        const val PANEL_FRACTION = 0.35f
        const val PANEL_MIN_DP = 240f
        const val PANEL_MAX_DP = 300f
        const val PANEL_MAX_FRACTION = 0.45f
        const val ART_MAX_DP = 176f
        const val ART_MIN_DP = 64f

        const val MINI_WIDTH_DP = 400f
        const val MINI_HEIGHT_DP = 72f

        const val PLAY_DP = 76f
        /** Previous and next. */
        const val SKIP_DP = 56f
        const val BUTTON_GAP_DP = 16f
        const val MINI_PLAY_DP = 56f
        const val MINI_SKIP_DP = 48f
        const val MINI_BUTTON_GAP_DP = 6f

        const val TOUCH_SLOP_DP = 8f

        /** Screens narrower than this times their height get the portrait layout. */
        const val PORTRAIT_BELOW_ASPECT = 1.2f

        /** The screen size, in dp, that the player and navigation card are designed for (the DHU's). */
        const val REFERENCE_WIDTH_DP = 800f
        const val REFERENCE_HEIGHT_DP = 480f
        const val MAX_UI_SCALE = 1.4f

        /**
         * How much to grow the player and navigation card on a [widthDp] x
         * [heightDp] screen: the square root of its area over the reference
         * screen's, so both a wider and a taller screen count, kept between 1
         * and [MAX_UI_SCALE]. 1920x720 at 240 dpi (1280x480 dp) gives 1.26.
         */
        fun uiScale(widthDp: Float, heightDp: Float): Float {
            val ratio = (widthDp * heightDp) / (REFERENCE_WIDTH_DP * REFERENCE_HEIGHT_DP)
            return sqrt(ratio.coerceAtLeast(0f)).coerceIn(1f, MAX_UI_SCALE)
        }

        /**
         * Lays out a [width] x [height] pixel visible area at [dpi].
         * [player] places the mini player. [hasMedia] is whether anything is
         * playing (or paused); with nothing, the mini player isn't shown, but
         * the split-screen panel is (it says nothing is playing).
         */
        fun compute(
            width: Int,
            height: Int,
            dpi: Int,
            mode: DashboardMode,
            player: PlayerPosition,
            parts: OverlayParts,
            hasMedia: Boolean,
        ): DashboardLayout {
            val w = width.coerceAtLeast(1)
            val h = height.coerceAtLeast(1)
            val density = dpi.coerceAtLeast(1) / 160f
            fun px(dp: Float): Int = (dp * density).roundToInt()
            val margin = px(MARGIN_DP)
            val portrait = w < h * PORTRAIT_BELOW_ASPECT
            val scale = uiScale(w / density, h / density)
            fun spx(dp: Float): Int = (dp * density * scale).roundToInt()

            val rail: PixelRect
            var map: PixelRect
            var playerColumn: PixelRect? = null
            var slots: PlayerSlots? = null

            if (!portrait) {
                val railWidth = px(RAIL_DP).coerceAtMost(w / 4)
                rail = PixelRect(0, 0, railWidth, h)
                map = PixelRect(railWidth, 0, w - railWidth, h)
                if (mode == DashboardMode.SPLIT) {
                    // The panel is always on the right, away from the driver's rail.
                    val available = w - railWidth
                    val panelWidth = (available * PANEL_FRACTION).roundToInt()
                        .coerceIn(spx(PANEL_MIN_DP), spx(PANEL_MAX_DP))
                        .coerceAtMost((available * PANEL_MAX_FRACTION).roundToInt())
                    val columnWidth = (panelWidth + 2 * margin).coerceAtMost(available - 1).coerceAtLeast(1)
                    val column = PixelRect(w - columnWidth, 0, columnWidth, h)
                    playerColumn = column
                    map = PixelRect(railWidth, 0, (column.left - railWidth).coerceAtLeast(1), h)
                    val panel = PixelRect(
                        column.left + margin,
                        margin,
                        (columnWidth - 2 * margin).coerceAtLeast(1),
                        (h - 2 * margin).coerceAtLeast(1),
                    )
                    slots = panelSlots(panel, scale, ::spx)
                } else if (player != PlayerPosition.HIDDEN && hasMedia) {
                    slots = miniSlots(map, player, margin, scale, ::spx)
                }
            } else {
                val railHeight = px(RAIL_PORTRAIT_DP).coerceAtMost(h / 4)
                rail = PixelRect(0, h - railHeight, w, railHeight)
                map = PixelRect(0, 0, w, h - railHeight)
                if (mode == DashboardMode.SPLIT && hasMedia) {
                    slots = miniSlots(map, player, margin, scale, ::spx)
                }
            }

            val (clock, buttons) = railButtons(rail, portrait, ::px)

            val mini = slots?.takeIf { it.mini }?.frame
            // The card mustn't run into a mini player below it on the same side.
            val navBottom = if (mini != null && mini.left < map.left + map.width / 2) {
                mini.top - margin
            } else {
                map.bottom - margin
            }
            // A narrow map (split screen on a small screen) gets the compact card.
            val compact = map.width < spx(OverlayLayout.COMPACT_BELOW_DP)
            val nav = OverlayLayout.stack(
                left = map.left + margin,
                top = map.top + margin,
                maxWidth = (map.width - 2 * margin).coerceAtLeast(1),
                maxBottom = navBottom,
                density = density,
                parts = parts,
                scale = scale * (if (compact) OverlayLayout.COMPACT_SCALE else 1f),
            )
            val obstacles = listOfNotNull(nav.bounds, mini)
            val clear = ClearArea.largest(map, obstacles, margin)

            return DashboardLayout(
                width = w,
                height = h,
                density = density,
                portrait = portrait,
                mode = mode,
                uiScale = scale,
                rail = rail,
                clock = clock,
                railButtons = buttons,
                map = map,
                playerColumn = playerColumn,
                player = slots,
                nav = nav,
                clear = clear,
            )
        }

        /**
         * The split-screen panel: app name, art, title, progress, then the
         * buttons at the bottom. [px] converts dp to pixels at [scale].
         */
        private fun panelSlots(panel: PixelRect, scale: Float, px: (Float) -> Int): PlayerSlots {
            val pad = px(16f)
            val inner = (panel.width - 2 * pad).coerceAtLeast(1)
            val left = panel.left + pad
            val source = PixelRect(left, panel.top + px(18f), inner, px(18f))

            // Previous, play/pause and next, centred along the bottom.
            val play = px(PLAY_DP)
            val skip = px(SKIP_DP)
            val gap = px(BUTTON_GAP_DP)
            val buttonsLeft = panel.left + (panel.width - (skip + gap + play + gap + skip)) / 2
            val playTop = panel.bottom - px(20f) - play
            val skipTop = playTop + (play - skip) / 2
            val previous = PixelRect(buttonsLeft, skipTop, skip, skip)
            val playPause = PixelRect(previous.right + gap, playTop, play, play)
            val nextRect = PixelRect(playPause.right + gap, skipTop, skip, skip)

            val progress = PixelRect(left, playTop - px(14f) - px(26f), inner, px(26f))
            val text = PixelRect(left, progress.top - px(14f) - px(46f), inner, px(46f))

            val artTop = source.bottom + px(14f)
            val room = text.top - px(14f) - artTop
            val artSize = minOf(room, inner, px(ART_MAX_DP))
            val art = if (artSize >= px(ART_MIN_DP)) {
                PixelRect(panel.left + (panel.width - artSize) / 2, artTop + (room - artSize) / 2, artSize, artSize)
            } else {
                null
            }
            return PlayerSlots(panel, mini = false, source, art, text, progress, previous, playPause, nextRect, scale)
        }

        /**
         * The floating mini player in the map's bottom corner on the player's
         * side. [px] converts dp to pixels at [scale].
         */
        private fun miniSlots(
            map: PixelRect,
            player: PlayerPosition,
            margin: Int,
            scale: Float,
            px: (Float) -> Int,
        ): PlayerSlots {
            val width = px(MINI_WIDTH_DP).coerceAtMost(map.width - 2 * margin).coerceAtLeast(1)
            val height = px(MINI_HEIGHT_DP)
            val left = if (player == PlayerPosition.LEFT) map.left + margin else map.right - margin - width
            val frame = PixelRect(left, map.bottom - margin - height, width, height)

            val pad = px(8f)
            val art = PixelRect(frame.left + pad, frame.top + (height - px(56f)) / 2, px(56f), px(56f))
            val skipSize = px(MINI_SKIP_DP)
            val playSize = px(MINI_PLAY_DP)
            val gap = px(MINI_BUTTON_GAP_DP)
            val skipTop = frame.top + (height - skipSize) / 2
            val next = PixelRect(frame.right - pad - skipSize, skipTop, skipSize, skipSize)
            val playPause = PixelRect(next.left - gap - playSize, frame.top + (height - playSize) / 2, playSize, playSize)
            val previous = PixelRect(playPause.left - gap - skipSize, skipTop, skipSize, skipSize)
            val textLeft = art.right + px(10f)
            val text = PixelRect(textLeft, frame.top, (previous.left - px(10f) - textLeft).coerceAtLeast(1), height)
            return PlayerSlots(
                frame,
                mini = true,
                source = null,
                art = art,
                text = text,
                progress = null,
                previous = previous,
                playPause = playPause,
                next = next,
                scale = scale,
            )
        }

        /**
         * The clock and buttons: the navigation app and music at the start,
         * the split/full toggle and exit at the end. On a rail too short for
         * everything, the start buttons go first.
         */
        private fun railButtons(
            rail: PixelRect,
            portrait: Boolean,
            px: (Float) -> Int,
        ): Pair<PixelRect, List<Hit>> {
            val size = px(RAIL_BUTTON_DP)
            val gap = px(RAIL_GAP_DP)
            val pad = px(RAIL_PADDING_DP)
            val start = mutableListOf(Control.MAPS, Control.MUSIC)
            val end = listOf(Control.TOGGLE, Control.EXIT)

            val length = if (portrait) rail.width else rail.height
            val clockLength = if (portrait) px(CLOCK_WIDTH_PORTRAIT_DP) else px(CLOCK_DP)
            val startOffset = pad + clockLength + pad
            fun endOfStart() = startOffset + start.size * size + (start.size - 1).coerceAtLeast(0) * gap
            val startOfEnd = length - pad - end.size * size - (end.size - 1) * gap
            while (start.isNotEmpty() && endOfStart() + gap > startOfEnd) start.removeAt(start.lastIndex)

            fun place(offset: Int): PixelRect = if (portrait) {
                PixelRect(rail.left + offset, rail.top + (rail.height - size) / 2, size, size)
            } else {
                PixelRect(rail.left + (rail.width - size) / 2, rail.top + offset, size, size)
            }
            val hits = mutableListOf<Hit>()
            start.forEachIndexed { i, control -> hits += Hit(control, place(startOffset + i * (size + gap))) }
            end.forEachIndexed { i, control -> hits += Hit(control, place(startOfEnd + i * (size + gap))) }
            val clock = if (portrait) {
                PixelRect(rail.left + pad, rail.top, clockLength, rail.height)
            } else {
                PixelRect(rail.left, rail.top + pad, rail.width, clockLength)
            }
            return clock to hits
        }

        private fun contains(r: PixelRect, x: Int, y: Int, slop: Int): Boolean =
            x >= r.left - slop && x < r.right + slop && y >= r.top - slop && y < r.bottom + slop

        private fun distanceToCentre(r: PixelRect, x: Int, y: Int): Long {
            val dx = (x - (r.left + r.width / 2)).toLong()
            val dy = (y - (r.top + r.height / 2)).toLong()
            return dx * dx + dy * dy
        }
    }
}

/** Finds the biggest rectangle of map that a few cards leave uncovered. */
object ClearArea {
    /**
     * The largest rectangle inside [area] that keeps [gap] pixels away from
     * every rectangle in [obstacles]. With no obstacles it's [area] itself.
     * Candidate edges are the area's edges and the obstacles' edges (plus
     * the gap), which is enough to find the best answer for a handful of
     * axis-aligned cards.
     */
    fun largest(area: PixelRect, obstacles: List<PixelRect>, gap: Int): PixelRect {
        val blocks = obstacles.map { PixelRect(it.left - gap, it.top - gap, it.width + 2 * gap, it.height + 2 * gap) }
            .filter { it.right > area.left && it.left < area.right && it.bottom > area.top && it.top < area.bottom }
        if (blocks.isEmpty()) return area
        val lefts = (listOf(area.left) + blocks.map { it.right }).filter { it in area.left until area.right }
        val rights = (listOf(area.right) + blocks.map { it.left }).filter { it in (area.left + 1)..area.right }
        val tops = (listOf(area.top) + blocks.map { it.bottom }).filter { it in area.top until area.bottom }
        val bottoms = (listOf(area.bottom) + blocks.map { it.top }).filter { it in (area.top + 1)..area.bottom }
        var best: PixelRect? = null
        var bestArea = 0L
        for (l in lefts) for (r in rights) {
            if (r <= l) continue
            for (t in tops) for (b in bottoms) {
                if (b <= t) continue
                val size = (r - l).toLong() * (b - t).toLong()
                if (size <= bestArea) continue
                val overlaps = blocks.any { it.left < r && it.right > l && it.top < b && it.bottom > t }
                if (!overlaps) {
                    best = PixelRect(l, t, r - l, b - t)
                    bestArea = size
                }
            }
        }
        // Everything covered (a tiny screen): fall back to the whole map rather than nothing.
        return best ?: area
    }
}
