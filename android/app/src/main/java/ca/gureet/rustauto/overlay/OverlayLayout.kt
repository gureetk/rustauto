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
 * Where the turn cards go on a car screen, in pixels of the car app's surface
 * (origin at its top left), and which part of the map they leave clear.
 *
 * Sizes are in dp and scaled by the head unit's dpi, so the cards are the same
 * physical size on every screen. On a landscape screen the cards are a column
 * on the left, like Android Auto's; on a portrait screen the turn card spans
 * the top and the ETA card the bottom. Card heights are fixed, so the layout
 * (and the area reported to the app) doesn't jump as the text changes.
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
    /**
     * The part of the surface the cards don't cover. Sent to the app as its
     * visible and stable area, so it keeps the vehicle and route in view.
     */
    val unobstructed: PixelRect,
) {
    /** [value] dp in pixels. */
    fun px(value: Float): Float = value * density

    companion object {
        /** Gap between the cards and the screen edge or the map. */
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

        const val ETA_HEIGHT_DP = 64f
        const val ETA_TIME_TEXT_DP = 24f
        const val ETA_DETAIL_TEXT_DP = 16f

        /** Turn card height: padding around the icon or the distance plus two lines of road. */
        val TURN_CARD_HEIGHT_DP: Float =
            2 * PADDING_DP + max(ICON_DP, DISTANCE_LINE_DP + ROAD_LINES * ROAD_LINE_DP)

        private const val COLUMN_FRACTION = 0.36f
        private const val COLUMN_MIN_DP = 220f
        private const val COLUMN_MAX_DP = 360f
        private const val COLUMN_MAX_FRACTION = 0.45f

        /**
         * Lays out [parts] on a [width] x [height] pixel surface at [dpi].
         * When the screen is too short for everything, the lanes go first,
         * then the "Then" strip, then the ETA card.
         */
        fun compute(width: Int, height: Int, dpi: Int, parts: OverlayParts): OverlayLayout {
            val w = width.coerceAtLeast(1)
            val h = height.coerceAtLeast(1)
            val density = dpi.coerceAtLeast(1) / 160f
            val full = PixelRect(0, 0, w, h)
            if (!parts.any) return OverlayLayout(density, null, null, null, null, full)

            fun px(dp: Float): Int = (dp * density).roundToInt()
            val margin = px(MARGIN_DP)
            val landscape = w >= h
            val columnWidth = if (landscape) {
                val widthDp = w / density
                val columnDp = (widthDp * COLUMN_FRACTION)
                    .coerceIn(COLUMN_MIN_DP, COLUMN_MAX_DP)
                    .coerceAtMost(widthDp * COLUMN_MAX_FRACTION)
                px(columnDp)
            } else {
                w - 2 * margin
            }.coerceIn(1, w)

            val cardHeight = px(TURN_CARD_HEIGHT_DP)
            val nextHeight = px(NEXT_HEIGHT_DP)
            val lanesHeight = px(LANES_HEIGHT_DP)
            val etaHeight = px(ETA_HEIGHT_DP)

            var showNext = parts.guidance && parts.next
            var showLanes = parts.guidance && parts.lanes
            var showEta = parts.eta
            fun stackBottom(): Int = margin +
                (if (parts.guidance) cardHeight else 0) +
                (if (showNext) nextHeight else 0) +
                (if (showLanes) lanesHeight else 0)
            val etaTop = h - margin - etaHeight
            fun fits(): Boolean = !parts.guidance || !showEta || stackBottom() + margin <= etaTop
            if (!fits()) showLanes = false
            if (!fits()) showNext = false
            if (!fits()) showEta = false

            var y = margin
            val turnCard = if (parts.guidance) PixelRect(margin, y, columnWidth, cardHeight).also { y = it.bottom } else null
            val nextStrip = if (showNext) PixelRect(margin, y, columnWidth, nextHeight).also { y = it.bottom } else null
            val lanes = if (showLanes) PixelRect(margin, y, columnWidth, lanesHeight).also { y = it.bottom } else null
            val eta = if (showEta) PixelRect(margin, etaTop.coerceAtLeast(0), columnWidth, etaHeight) else null

            val unobstructed = if (landscape) {
                val left = (margin + columnWidth + margin).coerceAtMost(w - 1)
                PixelRect(left, 0, w - left, h)
            } else {
                val top = if (turnCard != null) (y + margin).coerceAtMost(h - 1) else 0
                val bottom = if (eta != null) eta.top - margin else h
                PixelRect(0, top, w, (bottom - top).coerceAtLeast(1))
            }
            return OverlayLayout(density, turnCard, nextStrip, lanes, eta, unobstructed)
        }
    }
}
