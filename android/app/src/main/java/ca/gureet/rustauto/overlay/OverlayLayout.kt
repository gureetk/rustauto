package ca.gureet.rustauto.overlay

import ca.gureet.rustauto.compositor.PixelRect
import kotlin.math.roundToInt

/** Which parts of the overlay have something to show. */
data class OverlayParts(
    /** The turn card: a maneuver, or a message such as "Calculating route". */
    val guidance: Boolean,
    /** The "Then" tab under the turn card. */
    val next: Boolean = false,
    /** The app's lane guidance image. */
    val lanes: Boolean = false,
    /** Time, distance and arrival at the destination. */
    val eta: Boolean = false,
    /** The app has an End navigation button, drawn as an X at the start of the trip card. */
    val end: Boolean = false,
) {
    val any: Boolean get() = guidance || eta
}

/**
 * Where the navigation cards go, in pixels of the car app's surface (origin
 * at its top left), the way Vela's phone screen draws them. In the map's top
 * left corner, the turn card (the current maneuver, with the lane image along
 * its foot) and the "Then" tab hanging off its lower left. In the bottom left
 * one, the trip card (End, time left, distance and arrival).
 *
 * Sizes are in dp scaled by the head unit's dpi. [scale] grows the cards on
 * wide or large screens and shrinks them a little when the map is narrow.
 * Heights are fixed, so the cards (and the map area reported to the app)
 * don't jump as text changes.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
data class OverlayLayout(
    /** Pixels per dp. */
    val density: Float,
    /** The current maneuver, or a message such as "Calculating route". */
    val turnCard: PixelRect?,
    /** The most room the "Then" tab can take; it's drawn as wide as its text. */
    val nextStrip: PixelRect?,
    /** The strip along the turn card's foot, right under [turnCard]. */
    val lanes: PixelRect?,
    val eta: PixelRect?,
    /** Multiplies every size: the screen's UI scale, times [COMPACT_SCALE] for the compact cards. */
    val scale: Float = 1f,
    /** Around the turn card, its lanes and its tab, or null without them. */
    val guide: PixelRect? = null,
    /** The app's End navigation button, a square at the start of [eta]. */
    val end: PixelRect? = null,
) {
    /** [value] dp in pixels at these cards' [scale]. */
    fun px(value: Float): Float = value * density * scale

    /** The whole turn card: the maneuver and the lanes under it. */
    val card: PixelRect? get() = turnCard?.let { it.copy(height = it.height + (lanes?.height ?: 0)) }

    /** What the cards cover, apart: the map between them stays in view. */
    val cards: List<PixelRect> get() = listOfNotNull(guide, eta)

    companion object {
        /** The least between the turn card (or its tab) and the trip card. */
        const val GAP_DP = 8f
        /** The cards' corners, and the "Then" tab's. */
        const val CORNER_DP = 24f
        const val TAB_CORNER_DP = 16f

        // The turn card's sizes are Vela's.
        const val TURN_HEIGHT_DP = 112f
        const val ICON_DP = 72f
        /** From the card's edge to the arrow, and from the arrow to the text. */
        const val ICON_GAP_DP = 6f
        const val DISTANCE_TEXT_DP = 26f
        const val DISTANCE_LINE_DP = 32f
        /** The road when it fits on one line, and the size it wraps at when it doesn't. */
        const val ROAD_TEXT_DP = 28f
        const val ROAD_WRAPPED_TEXT_DP = 20f

        const val LANES_HEIGHT_DP = 48f
        const val LANES_IMAGE_DP = 32f

        const val NEXT_HEIGHT_DP = 40f
        const val NEXT_ICON_DP = 24f
        const val NEXT_TEXT_DP = 16f

        const val ETA_HEIGHT_DP = 68f
        const val ETA_TIME_TEXT_DP = 24f
        const val ETA_TIME_LINE_DP = 30f
        const val ETA_DETAIL_TEXT_DP = 16f
        const val ETA_DETAIL_LINE_DP = 22f
        /** The ring around End's X. */
        const val END_RING_DP = 48f

        /** Card width at scale 1, unless the dashboard asks for another. */
        const val CARD_WIDTH_DP = 280f

        /** The narrowest trip card that's still easy to read. */
        const val TRIP_MIN_WIDTH_DP = 220f

        /** Size of the compact card, used when the map is narrower than [COMPACT_BELOW_DP]. */
        const val COMPACT_SCALE = 0.85f
        const val COMPACT_BELOW_DP = 400f

        /**
         * Places [parts] along the left: the turn card with its top left at
         * ([left], [top]), and the trip card standing on [maxBottom]. They're
         * [widthDp] wide but at most [maxWidth] pixels ([tripMaxWidth] for
         * the trip card), with every size multiplied by [scale]. When there
         * isn't room for everything, the lanes go first, then the "Then" tab,
         * then the trip card. The maneuver always stays.
         */
        fun place(
            left: Int,
            top: Int,
            maxWidth: Int,
            maxBottom: Int,
            density: Float,
            parts: OverlayParts,
            scale: Float = 1f,
            widthDp: Float = CARD_WIDTH_DP,
            tripMaxWidth: Int = maxWidth,
        ): OverlayLayout {
            if (!parts.any) return OverlayLayout(density, null, null, null, null, scale)
            fun px(dp: Float): Int = (dp * density * scale).roundToInt()
            val width = px(widthDp).coerceAtMost(maxWidth).coerceAtLeast(1)
            val gap = px(GAP_DP)
            val turnHeight = px(TURN_HEIGHT_DP)
            val lanesHeight = px(LANES_HEIGHT_DP)
            val nextHeight = px(NEXT_HEIGHT_DP)
            val etaHeight = px(ETA_HEIGHT_DP)

            var showNext = parts.guidance && parts.next
            var showLanes = parts.guidance && parts.lanes
            var showEta = parts.eta
            /** How tall the turn card is with what's left of its lanes and tab. */
            fun guideHeight(): Int = when {
                !parts.guidance -> 0
                else -> turnHeight + (if (showLanes) lanesHeight else 0) + (if (showNext) nextHeight else 0)
            }
            fun tooTall(): Boolean = top + guideHeight() + (if (showEta) gap + etaHeight else 0) > maxBottom
            if (tooTall()) showLanes = false
            if (tooTall()) showNext = false
            if (tooTall() && parts.guidance) showEta = false

            var y = top
            fun next(height: Int): PixelRect = PixelRect(left, y, width, height).also { y = it.bottom }
            val turnCard = if (parts.guidance) next(turnHeight) else null
            val lanes = if (showLanes) next(lanesHeight) else null
            val nextStrip = if (showNext) next(nextHeight) else null
            val guide = turnCard?.copy(height = guideHeight())
            val eta = if (showEta) {
                PixelRect(left, (maxBottom - etaHeight).coerceAtLeast(top), width.coerceAtMost(tripMaxWidth).coerceAtLeast(1), etaHeight)
            } else {
                null
            }
            val end = eta?.takeIf { parts.end }?.let { PixelRect(it.left, it.top, it.height, it.height) }
            return OverlayLayout(density, turnCard, nextStrip, lanes, eta, scale, guide, end)
        }
    }
}
