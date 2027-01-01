package ca.gureet.rustauto.dashboard

import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.overlay.OverlayLayout
import ca.gureet.rustauto.overlay.OverlayParts
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Where the floating mini player goes in full screen (a setting on the
 * phone). The split-screen player is always on the right of a landscape
 * screen and across the bottom of a portrait one.
 */
enum class PlayerPosition {
    RIGHT,
    LEFT,

    /** No mini player in full screen, for cars with their own media screen. Split screen still has the player. */
    HIDDEN,
}

/**
 * How tall the music strip is in portrait split screen (a setting on the
 * phone), in dp: the height of the strip itself, without its margins.
 */
enum class PortraitPlayerSize(val heightDp: Float) {
    /** Big art, for tall screens. */
    LARGE(208f),
    STANDARD(112f),

    /** Thinnest: smaller art and buttons, and a progress bar without the times. */
    COMPACT(80f),
}

/** Split screen (map and music) or the map on its own. */
enum class DashboardMode { SPLIT, FULL }

/** Something on the car screen rustauto handles taps for. */
enum class Control {
    /** Rail: the navigation app, full screen. */
    MAPS,

    /** Rail: the media app full screen (Milestone 7), or back from it. */
    MUSIC,

    /** Rail: the unread conversations (Milestone 6), or back from them. */
    MESSAGES,

    /** Rail: the phone's voice assistant (an opt-in setting). */
    VOICE,

    /** Rail: stop the video and start it again, for a car screen that's stuck (a debugging setting). */
    RESTART_PICTURE,

    /** Rail: switch between split and full screen. */
    TOGGLE,

    /** Rail: open the app launcher (a grid of the maps and music apps), or close it. */
    APPS,

    /** Show the car's own screen (a tile in the app launcher). */
    EXIT,
    PREVIOUS,
    PLAY_PAUSE,
    NEXT,

    /** The player's art and title (not its buttons): the media app full screen. */
    OPEN_PLAYER,

    /** The trip card's X: the navigation app's End navigation button. */
    END_NAVIGATION,
}

/** A tappable [control] drawn at [rect]. */
data class Hit(val control: Control, val rect: PixelRect)

/** How the music player is laid out. */
enum class PlayerStyle {
    /** Split screen on a landscape screen: a tall panel beside the map. */
    PANEL,

    /** Split screen on a portrait screen: a strip across the bottom, under the map. */
    STRIP,

    /** Full screen: a small card floating over the map. */
    MINI,
}

/** Where the parts of the music player go. */
data class PlayerSlots(
    /** The panel, the strip or the floating mini player. */
    val frame: PixelRect,
    val style: PlayerStyle,
    /** The app's icon and name, where there's room for them (the panel). */
    val source: PixelRect?,
    /** Album art, if there's room. */
    val art: PixelRect?,
    /** Title and artist. */
    val text: PixelRect,
    /** Progress bar, with the times under it if [progressTimes]; not on the mini player. */
    val progress: PixelRect?,
    val previous: PixelRect,
    val playPause: PixelRect,
    val next: PixelRect,
    /** How much bigger than its dp sizes the player is drawn ([DashboardLayout.uiScale]). */
    val scale: Float = 1f,
    /** Whether the elapsed and total times go under the progress bar. */
    val progressTimes: Boolean = true,
    /** Title and artist text sizes in dp, and their line heights. */
    val titleDp: Float = 22f,
    val artistDp: Float = 16f,
    val titleLineDp: Float = 26f,
    val artistLineDp: Float = 20f,
    /** Title and artist on one line ("Title · Artist"), for the thinnest strip. */
    val oneLine: Boolean = false,
    /** Previous/next and play/pause icon sizes in dp. */
    val skipIconDp: Float = 28f,
    val playIconDp: Float = 34f,
    /** Corner radius of the card and of the art, in dp. */
    val cornerDp: Float = 28f,
    val artCornerDp: Float = 24f,
    /** False when the player is shrunk beside a message banner: no Previous button. */
    val showPrevious: Boolean = true,
    /** Title and artist centred in [text]'s height (beside the art) rather than from its top. */
    val centreText: Boolean = false,
) {
    val mini: Boolean get() = style == PlayerStyle.MINI

    /**
     * Part way ([t], 0 to 1) from this player to [to]: every place and size
     * in between, and the rest (style, buttons, one line) switching halfway.
     * For the player growing and shrinking beside a message banner.
     */
    fun towards(to: PlayerSlots, t: Float): PlayerSlots {
        if (t <= 0f) return this
        if (t >= 1f) return to
        fun f(a: Float, b: Float) = a + (b - a) * t
        fun r(a: PixelRect, b: PixelRect) = PixelRect(
            (a.left + (b.left - a.left) * t).roundToInt(),
            (a.top + (b.top - a.top) * t).roundToInt(),
            (a.width + (b.width - a.width) * t).roundToInt().coerceAtLeast(1),
            (a.height + (b.height - a.height) * t).roundToInt().coerceAtLeast(1),
        )
        fun r(a: PixelRect?, b: PixelRect?) = if (a != null && b != null) r(a, b) else if (t < 0.5f) a else b
        val late = if (t < 0.5f) this else to
        return late.copy(
            frame = r(frame, to.frame),
            source = r(source, to.source),
            art = r(art, to.art),
            text = r(text, to.text),
            progress = r(progress, to.progress),
            previous = r(previous, to.previous),
            playPause = r(playPause, to.playPause),
            next = r(next, to.next),
            scale = f(scale, to.scale),
            titleDp = f(titleDp, to.titleDp),
            artistDp = f(artistDp, to.artistDp),
            titleLineDp = f(titleLineDp, to.titleLineDp),
            artistLineDp = f(artistLineDp, to.artistLineDp),
            skipIconDp = f(skipIconDp, to.skipIconDp),
            playIconDp = f(playIconDp, to.playIconDp),
            cornerDp = f(cornerDp, to.cornerDp),
            artCornerDp = f(artCornerDp, to.artCornerDp),
        )
    }
}

/**
 * The car screen, in pixels of the visible area (the car app's surface,
 * origin at its top left). The map fills the whole screen and rustauto's
 * widgets float over it, 12 dp from the edges and from each other:
 *
 * - a pill-shaped rail on the driver's side with the clock and buttons, down
 *   the left of a landscape screen or along the bottom of a portrait (or
 *   near-square) one;
 * - the turn card in the top-left corner of the map, and the trip card (End,
 *   the time left and the arrival) in its bottom-left one;
 * - the music player in split screen: a tall card on the right of a
 *   landscape screen, or a strip above the rail on a portrait one
 *   ([PortraitPlayerSize]);
 * - in full screen, a mini player in a bottom corner of the map.
 *
 * [map] is the part of the map between the rail and the split-screen player,
 * where the navigation cards, the app's own cards and its map buttons go.
 * [clear] is the biggest rectangle of it that nothing covers. It goes to the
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
    /** The rail's pill. */
    val rail: PixelRect,
    /** Where the clock goes, inside [rail]. */
    val clock: PixelRect,
    val railButtons: List<Hit>,
    /** The map between the rail and the split-screen player. */
    val map: PixelRect,
    val player: PlayerSlots?,
    val nav: OverlayLayout,
    /** The map nothing covers; sent to the car app as its visible and stable area. */
    val clear: PixelRect,
) {
    /** [value] dp in pixels. */
    fun px(value: Float): Float = value * density

    /**
     * The same screen with the rail [t] of the way (0 to 1) from floating to
     * docked for a full-screen app: along the screen's whole edge, flush with
     * it. The clock and buttons only move with it, across the rail, so they
     * stay under the driver's finger. Nothing else changes, the map's areas
     * included.
     */
    fun docked(t: Float = 1f): DashboardLayout {
        val margin = px(MARGIN_DP).roundToInt()
        fun part(value: Int) = (value * t).roundToInt()
        val shift = part(margin)
        fun moved(r: PixelRect) = if (portrait) r.copy(top = r.top + shift) else r.copy(left = r.left - shift)
        val across = moved(rail)
        return copy(
            rail = if (portrait) {
                across.copy(left = rail.left - part(rail.left), width = rail.width + part(width - rail.width))
            } else {
                across.copy(top = rail.top - part(rail.top), height = rail.height + part(height - rail.height))
            },
            clock = moved(clock),
            railButtons = railButtons.map { it.copy(rect = moved(it.rect)) },
        )
    }

    /**
     * Where the media, phone and launcher screens go, on a floating layout: a
     * card over everything beside the rail (above it on a portrait screen),
     * [MARGIN_DP] from the edges, or with [fullScreen] all of the screen the
     * [docked] rail leaves.
     */
    fun appArea(fullScreen: Boolean): PixelRect {
        val bar = if (fullScreen) docked().rail else rail
        val m = if (fullScreen) 0 else px(MARGIN_DP).roundToInt()
        return if (portrait) {
            PixelRect(m, m, (width - 2 * m).coerceAtLeast(1), (bar.top - 2 * m).coerceAtLeast(1))
        } else {
            PixelRect(bar.right + m, m, (width - bar.right - 2 * m).coerceAtLeast(1), (height - 2 * m).coerceAtLeast(1))
        }
    }

    /** The buttons that take taps right now. */
    fun hits(withPlayer: Boolean): List<Hit> {
        val end = nav.end?.let { listOf(Hit(Control.END_NAVIGATION, it)) }.orEmpty()
        val slots = player
        if (!withPlayer || slots == null) return railButtons + end
        val previous = if (slots.showPrevious) listOf(Hit(Control.PREVIOUS, slots.previous)) else emptyList()
        return railButtons + end + previous +
            Hit(Control.PLAY_PAUSE, slots.playPause) +
            Hit(Control.NEXT, slots.next)
    }

    /**
     * The control under ([x], [y]), allowing [TOUCH_SLOP_DP] around each
     * button for fingers on a bumpy road. The nearest button wins. Elsewhere
     * on the player (the split-screen card, or the mini player when
     * [withPlayer]) is [Control.OPEN_PLAYER]. With [railOnly] (the media
     * screen covers the rest), only the rail's buttons count.
     */
    fun hitTest(x: Int, y: Int, withPlayer: Boolean, railOnly: Boolean = false): Control? {
        val slop = px(TOUCH_SLOP_DP).roundToInt()
        val hits = hits(withPlayer && !railOnly).filter { !(railOnly && it.control == Control.END_NAVIGATION) }
        val button = PixelRect.nearest(hits, x, y, slop) { it.rect }?.control
        if (button != null || railOnly) return button
        val slots = player ?: return null
        val shown = !slots.mini || withPlayer
        return if (shown && slots.frame.contains(x, y)) Control.OPEN_PLAYER else null
    }

    companion object {
        /** Rail width (landscape) or height (portrait). */
        const val RAIL_DP = 72f
        const val RAIL_BUTTON_DP = 56f
        /** The same gap between every pair of rail buttons. */
        const val RAIL_GAP_DP = 8f
        /** The least it shrinks to on a rail that's a little short for all its buttons. */
        const val RAIL_MIN_GAP_DP = 6f
        /** From the pill's ends to the clock and the last button; (72 - 56) / 2, as on its sides. */
        const val RAIL_PADDING_DP = 8f
        /** The clock with the phone's signal and battery under it. */
        const val CLOCK_DP = 60f
        const val CLOCK_WIDTH_PORTRAIT_DP = 64f

        /** From the screen's edges to the widgets, and between widgets. */
        const val MARGIN_DP = 12f
        /** The split-screen player's share of the screen's width. */
        const val PANEL_FRACTION = 0.33f
        const val PANEL_MIN_DP = 240f
        const val PANEL_MAX_DP = 300f
        const val PANEL_MAX_FRACTION = 0.45f
        const val ART_MAX_DP = 176f
        const val ART_MIN_DP = 64f

        const val MINI_WIDTH_DP = 400f
        const val MINI_HEIGHT_DP = 72f

        const val PLAY_DP = 72f
        /** Previous and next. */
        const val SKIP_DP = 56f
        const val BUTTON_GAP_DP = 12f
        const val MINI_PLAY_DP = 56f
        const val MINI_SKIP_DP = 48f
        const val MINI_BUTTON_GAP_DP = 4f

        /** The navigation card's width over a split-screen map, and over a wide one. */
        const val NAV_WIDTH_DP = 280f
        const val NAV_WIDE_WIDTH_DP = 300f
        const val NAV_WIDE_MAP_DP = 600f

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
         * [player] places the mini player and [portraitPlayer] sizes the
         * portrait strip. [hasMedia] is whether anything is playing (or
         * paused); with nothing, the mini player isn't shown, but the
         * split-screen player is (it says nothing is playing).
         */
        fun compute(
            width: Int,
            height: Int,
            dpi: Int,
            mode: DashboardMode,
            player: PlayerPosition,
            parts: OverlayParts,
            hasMedia: Boolean,
            portraitPlayer: PortraitPlayerSize = PortraitPlayerSize.STANDARD,
            voiceButton: Boolean = false,
            restartButton: Boolean = false,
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
            val map: PixelRect
            var slots: PlayerSlots? = null

            if (!portrait) {
                val railWidth = px(RAIL_DP).coerceAtMost(w / 4)
                rail = PixelRect(margin, margin, railWidth, (h - 2 * margin).coerceAtLeast(1))
                if (mode == DashboardMode.SPLIT) {
                    // The player is always on the right, away from the driver's rail.
                    val available = w - rail.right
                    val panelWidth = (w * PANEL_FRACTION).roundToInt()
                        .coerceIn(spx(PANEL_MIN_DP), spx(PANEL_MAX_DP))
                        .coerceAtMost((available * PANEL_MAX_FRACTION).roundToInt())
                        .coerceAtLeast(1)
                    val panel = PixelRect(w - margin - panelWidth, margin, panelWidth, (h - 2 * margin).coerceAtLeast(1))
                    map = PixelRect(rail.right, 0, (panel.left - rail.right).coerceAtLeast(1), h)
                    slots = panelSlots(panel, scale, ::spx)
                } else {
                    map = PixelRect(rail.right, 0, (w - rail.right).coerceAtLeast(1), h)
                    if (player != PlayerPosition.HIDDEN && hasMedia) slots = miniSlots(map, player, margin, scale, ::spx)
                }
            } else {
                val railHeight = px(RAIL_DP).coerceAtMost(h / 4)
                rail = PixelRect(margin, h - margin - railHeight, (w - 2 * margin).coerceAtLeast(1), railHeight)
                if (mode == DashboardMode.SPLIT) {
                    // Music across the bottom, above the rail. The strip is drawn at its
                    // design size (dp), not grown with the screen, so it stays as thin as chosen.
                    val stripHeight = px(portraitPlayer.heightDp)
                        .coerceAtMost(rail.top - 2 * margin - 1)
                        .coerceAtLeast(1)
                    val strip = PixelRect(margin, rail.top - margin - stripHeight, (w - 2 * margin).coerceAtLeast(1), stripHeight)
                    map = PixelRect(0, 0, w, strip.top.coerceAtLeast(1))
                    slots = stripSlots(strip, portraitPlayer, ::px)
                } else {
                    map = PixelRect(0, 0, w, rail.top.coerceAtLeast(1))
                    if (player != PlayerPosition.HIDDEN && hasMedia) slots = miniSlots(map, player, margin, scale, ::spx)
                }
            }

            val (clock, buttons) = railButtons(rail, portrait, voiceButton, restartButton, ::px)

            val mini = slots?.takeIf { it.mini }?.frame
            // A narrow map (split screen on a small screen) gets the compact cards.
            val compact = map.width < spx(OverlayLayout.COMPACT_BELOW_DP)
            val navScale = scale * (if (compact) OverlayLayout.COMPACT_SCALE else 1f)
            val navLeft = map.left + margin
            // The trip card stands beside a mini player on the right, a little narrower if it has
            // to be; without room for that, or with the player in its corner, it stands on it.
            val besideMini = if (mini == null) map.width - 2 * margin else mini.left - margin - navLeft
            val onMini = besideMini < (OverlayLayout.TRIP_MIN_WIDTH_DP * density * navScale).roundToInt().coerceAtMost(map.width - 2 * margin)
            val nav = OverlayLayout.place(
                left = navLeft,
                top = map.top + margin,
                maxWidth = (map.width - 2 * margin).coerceAtLeast(1),
                maxBottom = if (mini != null && onMini) mini.top - margin else map.bottom - margin,
                density = density,
                parts = parts,
                scale = navScale,
                widthDp = if (map.width >= spx(NAV_WIDE_MAP_DP)) NAV_WIDE_WIDTH_DP else NAV_WIDTH_DP,
                tripMaxWidth = (if (onMini) map.width - 2 * margin else besideMini).coerceAtLeast(1),
            )
            val obstacles = nav.cards + listOfNotNull(mini)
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
                player = slots,
                nav = nav,
                clear = clear,
            )
        }

        /**
         * The split-screen card: the app, the art, title and artist and the
         * progress bar from the top, and previous, play/pause and next along
         * the bottom. The art takes what height is left, up to [ART_MAX_DP].
         * [px] converts dp to pixels at [scale].
         */
        private fun panelSlots(panel: PixelRect, scale: Float, px: (Float) -> Int): PlayerSlots {
            val pad = px(16f)
            val inner = (panel.width - 2 * pad).coerceAtLeast(1)
            val left = panel.left + pad
            val source = PixelRect(left, panel.top + pad, inner, px(24f))

            // Previous, play/pause and next, centred along the bottom.
            val play = px(PLAY_DP)
            val skip = px(SKIP_DP)
            val gap = px(BUTTON_GAP_DP)
            val buttonsLeft = panel.left + (panel.width - (skip + gap + play + gap + skip)) / 2
            val playTop = panel.bottom - pad - play
            val skipTop = playTop + (play - skip) / 2
            val previous = PixelRect(buttonsLeft, skipTop, skip, skip)
            val playPause = PixelRect(previous.right + gap, playTop, play, play)
            val nextRect = PixelRect(playPause.right + gap, skipTop, skip, skip)

            // Under the art: 12 dp, title and artist (46), 14 dp, the progress bar and times (28).
            val textHeight = px(46f)
            val progressHeight = px(28f)
            val below = px(12f) + textHeight + px(14f) + progressHeight
            val artTop = source.bottom + px(10f)
            val room = playTop - pad - below - artTop
            val artSize = minOf(room, (inner * 0.72f).roundToInt(), px(ART_MAX_DP))
            val art = if (artSize >= px(ART_MIN_DP)) {
                PixelRect(panel.left + (panel.width - artSize) / 2, artTop, artSize, artSize)
            } else {
                null
            }
            val textTop = art?.let { it.bottom + px(12f) } ?: artTop
            val text = PixelRect(left, textTop, inner, textHeight)
            val progress = PixelRect(left, text.bottom + px(14f), inner, progressHeight)
            return PlayerSlots(
                frame = panel,
                style = PlayerStyle.PANEL,
                source = source,
                art = art,
                text = text,
                progress = progress,
                previous = previous,
                playPause = playPause,
                next = nextRect,
                scale = scale,
            )
        }

        /**
         * The portrait split-screen strip, sized for [size]: art on the left,
         * then title, artist and progress, with previous, play/pause and next
         * on the right (under the text on the large strip).
         */
        private fun stripSlots(strip: PixelRect, size: PortraitPlayerSize, px: (Float) -> Int): PlayerSlots {
            val spec = when (size) {
                PortraitPlayerSize.LARGE -> StripSpec(
                    art = 176f, artCorner = 28f, pad = 16f, play = 76f, skip = 60f, gap = 16f,
                    title = 28f, titleLine = 32f, artist = 20f, artistLine = 24f, times = true, corner = 28f,
                )
                PortraitPlayerSize.STANDARD -> StripSpec(
                    art = 88f, artCorner = 20f, pad = 12f, play = 64f, skip = 52f, gap = 8f,
                    title = 22f, titleLine = 26f, artist = 16f, artistLine = 20f, times = true, corner = 28f,
                )
                PortraitPlayerSize.COMPACT -> StripSpec(
                    art = 64f, artCorner = 16f, pad = 8f, play = 56f, skip = 48f, gap = 8f,
                    title = 20f, titleLine = 24f, artist = 20f, artistLine = 0f, times = false,
                    corner = PortraitPlayerSize.COMPACT.heightDp / 2f,
                )
            }
            val pad = px(spec.pad)
            val h = strip.height
            // Narrow screens get smaller art so the title keeps some room.
            val artSize = px(spec.art)
                .coerceAtMost(h - 2 * pad)
                .coerceAtMost(strip.width / 4)
                .coerceAtLeast(1)
            val art = PixelRect(strip.left + pad, strip.top + (h - artSize) / 2, artSize, artSize)
            val textLeft = art.right + px(14f)

            val play = px(spec.play)
            val skip = px(spec.skip)
            val gap = px(spec.gap)
            val row = skip + gap + play + gap + skip
            val titleBlock = px(spec.titleLine) + px(spec.artistLine)
            val progressHeight = if (spec.times) px(28f) else px(4f)

            if (size == PortraitPlayerSize.LARGE) {
                // Text, progress, then the buttons centred under them.
                val textWidth = (strip.right - pad - textLeft).coerceAtLeast(1)
                val block = titleBlock + px(18f) + progressHeight + px(14f) + play
                val top = strip.top + ((h - block) / 2).coerceAtLeast(px(8f))
                val text = PixelRect(textLeft, top, textWidth, titleBlock)
                val progress = PixelRect(textLeft, text.bottom + px(18f), textWidth, progressHeight)
                val playTop = progress.bottom + px(14f)
                val buttonsLeft = textLeft + (textWidth - row) / 2
                val skipTop = playTop + (play - skip) / 2
                val previous = PixelRect(buttonsLeft, skipTop, skip, skip)
                val playPause = PixelRect(previous.right + gap, playTop, play, play)
                val next = PixelRect(playPause.right + gap, skipTop, skip, skip)
                return stripOf(strip, spec, art, text, progress, previous, playPause, next)
            }

            val right = strip.right - px(if (size == PortraitPlayerSize.COMPACT) 14f else 16f)
            val skipTop = strip.top + (h - skip) / 2
            val next = PixelRect(right - skip, skipTop, skip, skip)
            val playPause = PixelRect(next.left - gap - play, strip.top + (h - play) / 2, play, play)
            val previous = PixelRect(playPause.left - gap - skip, skipTop, skip, skip)
            val textWidth = (previous.left - px(14f) - textLeft).coerceAtLeast(1)
            val progressGap = px(if (spec.times) 10f else 8f)
            val block = titleBlock + progressGap + progressHeight
            val top = strip.top + (h - block) / 2
            val text = PixelRect(textLeft, top, textWidth, titleBlock)
            val progress = PixelRect(textLeft, text.bottom + progressGap, textWidth, progressHeight)
            return stripOf(strip, spec, art, text, progress, previous, playPause, next)
        }

        private fun stripOf(
            strip: PixelRect,
            spec: StripSpec,
            art: PixelRect,
            text: PixelRect,
            progress: PixelRect,
            previous: PixelRect,
            playPause: PixelRect,
            next: PixelRect,
        ) = PlayerSlots(
            frame = strip,
            style = PlayerStyle.STRIP,
            source = null,
            art = art,
            text = text,
            progress = progress,
            previous = previous,
            playPause = playPause,
            next = next,
            progressTimes = spec.times,
            titleDp = spec.title,
            artistDp = spec.artist,
            titleLineDp = spec.titleLine,
            artistLineDp = spec.artistLine,
            oneLine = spec.artistLine == 0f,
            cornerDp = spec.corner,
            artCornerDp = spec.artCorner,
        )

        private class StripSpec(
            val art: Float,
            val artCorner: Float,
            val pad: Float,
            val play: Float,
            val skip: Float,
            val gap: Float,
            val title: Float,
            val titleLine: Float,
            val artist: Float,
            /** 0 puts the artist on the title's line. */
            val artistLine: Float,
            val times: Boolean,
            val corner: Float,
        )

        /**
         * The floating mini player, a pill in the map's bottom corner on the
         * player's side: round art, title and artist, previous, play/pause
         * and next. [px] converts dp to pixels at [scale].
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
            val artSize = px(56f)
            val art = PixelRect(frame.left + pad, frame.top + (height - artSize) / 2, artSize, artSize)
            val skipSize = px(MINI_SKIP_DP)
            val playSize = px(MINI_PLAY_DP)
            val gap = px(MINI_BUTTON_GAP_DP)
            val skipTop = frame.top + (height - skipSize) / 2
            val next = PixelRect(frame.right - pad - skipSize, skipTop, skipSize, skipSize)
            val playPause = PixelRect(next.left - gap - playSize, frame.top + (height - playSize) / 2, playSize, playSize)
            val previous = PixelRect(playPause.left - gap - skipSize, skipTop, skipSize, skipSize)
            val textLeft = art.right + px(12f)
            val text = PixelRect(textLeft, frame.top, (previous.left - px(8f) - textLeft).coerceAtLeast(1), height)
            return PlayerSlots(
                frame,
                style = PlayerStyle.MINI,
                source = null,
                art = art,
                text = text,
                progress = null,
                previous = previous,
                playPause = playPause,
                next = next,
                scale = scale,
                titleDp = 18f,
                artistDp = 14f,
                titleLineDp = 22f,
                artistLineDp = 18f,
                skipIconDp = 24f,
                playIconDp = 28f,
                cornerDp = MINI_HEIGHT_DP / 2f,
                artCornerDp = 28f,
            )
        }

        /**
         * The clock and buttons: the navigation app, music and messages after
         * the clock, the Restart picture button (with the setting on), the
         * split/full toggle and the apps button at the far end, with the same
         * gap between every pair. The gap shrinks a little (to
         * [RAIL_MIN_GAP_DP]) if that makes room for everything. On a rail
         * still too short, the voice button goes first, then Restart picture,
         * then the start buttons, last one first. The start buttons are
         * centred: along a portrait rail, and between the clock and the end
         * buttons on a landscape one.
         */
        private fun railButtons(
            rail: PixelRect,
            portrait: Boolean,
            voiceButton: Boolean,
            restartButton: Boolean,
            px: (Float) -> Int,
        ): Pair<PixelRect, List<Hit>> {
            val size = px(RAIL_BUTTON_DP)
            val pad = px(RAIL_PADDING_DP)
            val start = mutableListOf(Control.MAPS, Control.MUSIC, Control.MESSAGES)
            if (voiceButton) start += Control.VOICE
            val end = mutableListOf(Control.TOGGLE, Control.APPS)
            if (restartButton) end.add(0, Control.RESTART_PICTURE)

            val length = if (portrait) rail.width else rail.height
            val clockLength = if (portrait) px(CLOCK_WIDTH_PORTRAIT_DP) else px(CLOCK_DP)
            // One gap before each button.
            fun roomForGap(): Int = (length - 2 * pad - clockLength) / (start.size + end.size) - size
            while (start.isNotEmpty() && roomForGap() < px(RAIL_MIN_GAP_DP)) {
                if (!start.remove(Control.VOICE) && !end.remove(Control.RESTART_PICTURE)) start.removeAt(start.lastIndex)
            }
            val gap = roomForGap().coerceIn(px(RAIL_MIN_GAP_DP), px(RAIL_GAP_DP))
            val minStart = pad + clockLength + gap
            fun groupLength(count: Int) = count * size + (count - 1).coerceAtLeast(0) * gap
            val startOfEnd = length - pad - groupLength(end.size)
            // Centred along the rail (portrait), or between the clock and the end buttons (landscape).
            val startOffset = if (portrait) {
                ((length - groupLength(start.size)) / 2)
                    .coerceAtMost(startOfEnd - gap - groupLength(start.size))
                    .coerceAtLeast(minStart)
            } else {
                (minStart + (startOfEnd - gap - minStart - groupLength(start.size)) / 2).coerceAtLeast(minStart)
            }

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

    /**
     * [clear] short of the map buttons' [pill] down its right side, with
     * [gap] pixels between. The app centres the vehicle in its visible area
     * and keeps its corner pieces (Vela's street name and speed limit sign)
     * in its stable one: cutting both the same keeps the name under the
     * vehicle, and the sign out from under the buttons.
     */
    fun besidePill(clear: PixelRect, pill: PixelRect?, gap: Int): PixelRect =
        if (pill != null && pill.left - gap > clear.left && pill.left < clear.right) {
            clear.copy(width = pill.left - gap - clear.left)
        } else {
            clear
        }
}
