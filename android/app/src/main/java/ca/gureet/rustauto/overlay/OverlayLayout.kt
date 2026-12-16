package ca.gureet.rustauto.overlay

import ca.gureet.rustauto.compositor.PixelRect
import kotlin.math.max
import kotlin.math.roundToInt

/** Which parts of the overlay have something to show. */
data class OverlayParts(
    /** The turn card: a maneuver, or a message such as "Calculating route". */
    val guidance: Boolean,
    /** The "Then" strip under the turn card. */
    val next: Boolean = false,
    /** The app's lane guidance image. */
    val lanes: Boolean = false,
    /** Time, distance and arrival at the destination. */
    val eta: Boolean = false,
) {
    val any: Boolean get() = guidance || eta
}

/**
 * Where the navigation card goes, in pixels of the car app's surface (origin
 * at its top left): the turn card, then the "Then" strip, the lane image and
 * the ETA strip, stacked as one card in the map's top corner.
 *
 * Sizes are in dp scaled by the head unit's dpi. [scale] grows the card on
 * wide or large screens and shrinks it a little when the map is narrow
 * (split screen on an 800x480 head unit). Heights are fixed, so the card
 * (and the map area reported to the app) doesn't jump as text changes.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
data class OverlayLayout(
    /** Pixels per dp. */
    val density: Float,
    val turnCard: PixelRect?,
    val nextStrip: PixelRect?,
    val lanes: PixelRect?,
    val eta: PixelRect?,
    /** Multiplies every size: the screen's UI scale, times [COMPACT_SCALE] for the compact card. */
    val scale: Float = 1f,
) {
    /** [value] dp in pixels at this card's [scale]. */
    fun px(value: Float): Float = value * density * scale

    /** The whole card, or null when nothing shows. */
    val bounds: PixelRect?
        get() {
            val parts = listOfNotNull(turnCard, nextStrip, lanes, eta)
            val first = parts.firstOrNull() ?: return null
            val bottom = parts.maxOf { it.bottom }
            return PixelRect(first.left, first.top, first.width, bottom - first.top)
        }

    companion object {
        /** Gap between the card and the edge of the map. */
        const val MARGIN_DP = 8f
        const val PADDING_DP = 12f
        const val CORNER_DP = 12f

        const val ICON_DP = 56f
        const val DISTANCE_TEXT_DP = 30f
        const val DISTANCE_LINE_DP = 36f
        const val ROAD_TEXT_DP = 20f
        const val ROAD_LINE_DP = 24f
        const val ROAD_LINES = 2

        const val NEXT_HEIGHT_DP = 40f
        const val NEXT_ICON_DP = 24f
        const val NEXT_TEXT_DP = 16f

        const val LANES_HEIGHT_DP = 40f
        const val LANES_IMAGE_DP = 32f

        const val ETA_HEIGHT_DP = 40f
        const val ETA_TIME_TEXT_DP = 20f
        const val ETA_DETAIL_TEXT_DP = 16f

        /** Card width at scale 1; the compact card is this times [COMPACT_SCALE]. */
        const val CARD_WIDTH_DP = 272f

        /** Size of the compact card, used when the map is narrower than [COMPACT_BELOW_DP]. */
        const val COMPACT_SCALE = 0.85f
        const val COMPACT_BELOW_DP = 560f

        /** Turn card height: padding around the icon or the distance plus two lines of road. */
        val TURN_CARD_HEIGHT_DP: Float =
            2 * PADDING_DP + max(ICON_DP, DISTANCE_LINE_DP + ROAD_LINES * ROAD_LINE_DP)

        /** Nothing to show. */
        fun empty(density: Float): OverlayLayout = OverlayLayout(density, null, null, null, null)

        /**
         * Stacks [parts] into one card whose top left is ([left], [top]),
         * at most [maxWidth] wide and ending above [maxBottom], with every
         * size multiplied by [scale]. When there isn't room for everything,
         * the lanes go first, then the "Then" strip, then the ETA. The turn
         * card always stays.
         */
        fun stack(
            left: Int,
            top: Int,
            maxWidth: Int,
            maxBottom: Int,
            density: Float,
            parts: OverlayParts,
            scale: Float = 1f,
        ): OverlayLayout {
            if (!parts.any) return OverlayLayout(density, null, null, null, null, scale)
            fun px(dp: Float): Int = (dp * density * scale).roundToInt()
            val width = px(CARD_WIDTH_DP).coerceAtMost(maxWidth).coerceAtLeast(1)

            val cardHeight = px(TURN_CARD_HEIGHT_DP)
            val nextHeight = px(NEXT_HEIGHT_DP)
            val lanesHeight = px(LANES_HEIGHT_DP)
            val etaHeight = px(ETA_HEIGHT_DP)

            var showNext = parts.guidance && parts.next
            var showLanes = parts.guidance && parts.lanes
            var showEta = parts.eta
            fun bottom(): Int = top +
                (if (parts.guidance) cardHeight else 0) +
                (if (showNext) nextHeight else 0) +
                (if (showLanes) lanesHeight else 0) +
                (if (showEta) etaHeight else 0)
            if (bottom() > maxBottom) showLanes = false
            if (bottom() > maxBottom) showNext = false
            if (bottom() > maxBottom && parts.guidance) showEta = false

            var y = top
            fun next(height: Int): PixelRect = PixelRect(left, y, width, height).also { y = it.bottom }
            val turnCard = if (parts.guidance) next(cardHeight) else null
            val nextStrip = if (showNext) next(nextHeight) else null
            val lanes = if (showLanes) next(lanesHeight) else null
            val eta = if (showEta) next(etaHeight) else null
            return OverlayLayout(density, turnCard, nextStrip, lanes, eta, scale)
        }
    }
}
