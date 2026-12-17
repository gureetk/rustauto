package ca.gureet.rustauto.overlay

import ca.gureet.rustauto.compositor.PixelRect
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
    /** The app has an End navigation button, drawn as an X at the end of the ETA row. */
    val end: Boolean = false,
) {
    val any: Boolean get() = guidance || eta
}

/**
 * Where the navigation card goes, in pixels of the car app's surface (origin
 * at its top left): one widget card in the map's top corner holding the turn
 * block (the current maneuver on the accent colour), the "Then" row, the
 * lane image and the ETA block, 4 dp apart inside 8 dp of padding.
 *
 * Sizes are in dp scaled by the head unit's dpi. [scale] grows the card on
 * wide or large screens and shrinks it a little when the map is narrow.
 * Heights are fixed, so the card (and the map area reported to the app)
 * doesn't jump as text changes.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
data class OverlayLayout(
    /** Pixels per dp. */
    val density: Float,
    /** The current maneuver, or a message such as "Calculating route". */
    val turnCard: PixelRect?,
    val nextStrip: PixelRect?,
    val lanes: PixelRect?,
    val eta: PixelRect?,
    /** Multiplies every size: the screen's UI scale, times [COMPACT_SCALE] for the compact card. */
    val scale: Float = 1f,
    /** The widget card around them all, or null when nothing shows. */
    val frame: PixelRect? = null,
    /** The app's End navigation button, a square at the end of [eta]. */
    val end: PixelRect? = null,
) {
    /** [value] dp in pixels at this card's [scale]. */
    fun px(value: Float): Float = value * density * scale

    /** The whole card, or null when nothing shows. */
    val bounds: PixelRect? get() = frame

    companion object {
        /** Inside the card, around the blocks. */
        const val PADDING_DP = 8f
        /** Between the blocks. */
        const val GAP_DP = 4f
        /** The card's corners, and the blocks' inside it. */
        const val CORNER_DP = 28f
        const val BLOCK_CORNER_DP = 22f

        const val ICON_DP = 64f
        const val DISTANCE_TEXT_DP = 40f
        const val DISTANCE_LINE_DP = 44f
        const val ROAD_TEXT_DP = 22f
        const val ROAD_LINE_DP = 28f

        const val TURN_HEIGHT_DP = 108f

        const val NEXT_HEIGHT_DP = 48f
        const val NEXT_ICON_DP = 28f
        const val NEXT_LABEL_DP = 16f
        const val NEXT_TEXT_DP = 18f

        const val LANES_HEIGHT_DP = 48f
        const val LANES_IMAGE_DP = 32f

        const val ETA_HEIGHT_DP = 60f
        const val ETA_TIME_TEXT_DP = 26f
        const val ETA_TIME_LINE_DP = 28f
        const val ETA_DETAIL_TEXT_DP = 15f
        const val ETA_DETAIL_LINE_DP = 18f

        /** Card width at scale 1, unless the dashboard asks for another. */
        const val CARD_WIDTH_DP = 280f

        /** Size of the compact card, used when the map is narrower than [COMPACT_BELOW_DP]. */
        const val COMPACT_SCALE = 0.85f
        const val COMPACT_BELOW_DP = 400f

        /** Nothing to show. */
        fun empty(density: Float): OverlayLayout = OverlayLayout(density, null, null, null, null)

        /**
         * Stacks [parts] into one card whose top left is ([left], [top]),
         * [widthDp] wide but at most [maxWidth] pixels, and ending above
         * [maxBottom], with every size multiplied by [scale]. When there
         * isn't room for everything, the lanes go first, then the "Then"
         * row, then the ETA. The turn block always stays.
         */
        fun stack(
            left: Int,
            top: Int,
            maxWidth: Int,
            maxBottom: Int,
            density: Float,
            parts: OverlayParts,
            scale: Float = 1f,
            widthDp: Float = CARD_WIDTH_DP,
        ): OverlayLayout {
            if (!parts.any) return OverlayLayout(density, null, null, null, null, scale)
            fun px(dp: Float): Int = (dp * density * scale).roundToInt()
            val width = px(widthDp).coerceAtMost(maxWidth).coerceAtLeast(1)
            val pad = px(PADDING_DP)
            val gap = px(GAP_DP)
            val inner = (width - 2 * pad).coerceAtLeast(1)

            val turnHeight = px(TURN_HEIGHT_DP)
            val nextHeight = px(NEXT_HEIGHT_DP)
            val lanesHeight = px(LANES_HEIGHT_DP)
            val etaHeight = px(ETA_HEIGHT_DP)

            var showNext = parts.guidance && parts.next
            var showLanes = parts.guidance && parts.lanes
            var showEta = parts.eta
            fun bottom(): Int {
                val blocks = listOfNotNull(
                    turnHeight.takeIf { parts.guidance },
                    nextHeight.takeIf { showNext },
                    lanesHeight.takeIf { showLanes },
                    etaHeight.takeIf { showEta },
                )
                return top + 2 * pad + blocks.sum() + (blocks.size - 1).coerceAtLeast(0) * gap
            }
            if (bottom() > maxBottom) showLanes = false
            if (bottom() > maxBottom) showNext = false
            if (bottom() > maxBottom && parts.guidance) showEta = false

            var y = top + pad
            fun next(height: Int): PixelRect = PixelRect(left + pad, y, inner, height).also { y = it.bottom + gap }
            val turnCard = if (parts.guidance) next(turnHeight) else null
            val nextStrip = if (showNext) next(nextHeight) else null
            val lanes = if (showLanes) next(lanesHeight) else null
            val eta = if (showEta) next(etaHeight) else null
            val frame = PixelRect(left, top, width, bottom() - top)
            val end = eta?.takeIf { parts.end }?.let { PixelRect(it.right - it.height, it.top, it.height, it.height) }
            return OverlayLayout(density, turnCard, nextStrip, lanes, eta, scale, frame, end)
        }
    }
}
