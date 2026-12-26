package ca.gureet.rustauto.projection

import ca.gureet.rustauto.compositor.PixelRect
import kotlin.math.roundToInt

/** How many pixels in from each side of the driver display the car may cover with its gauges. */
data class CoveredEdges(val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0)

/**
 * Where things go on a driver display with an app's own map: the map fills
 * the picture, and what has to stay readable goes in [clear], the part the
 * car's gauges leave free.
 */
data class DriverMapLayout(
    val clear: PixelRect,
    /** Where the app should keep the vehicle: [clear], above the trip pill if there is one. */
    val map: PixelRect,
    val pillHeight: Int,
    private val margin: Int,
) {
    /** The space at each end of the trip pill. */
    val pillPadding: Int get() = (pillHeight * PILL_PADDING).roundToInt()

    /** The trip pill at the bottom of [clear], in the middle, around text [textWidth] pixels wide. */
    fun pill(textWidth: Int): PixelRect {
        val width = (textWidth + 2 * pillPadding).coerceAtMost(clear.width)
        return PixelRect(
            left = clear.left + (clear.width - width) / 2,
            top = clear.bottom - margin - pillHeight,
            width = width,
            height = pillHeight,
        )
    }

    companion object {
        private const val PILL_HEIGHT = 0.12f

        /** A share of the pill's height. */
        private const val PILL_PADDING = 0.65f
        private const val MARGIN = 0.03f

        /** For a [width] x [height] picture with [covered] edges, and room for the trip [pill] or not. */
        fun of(width: Int, height: Int, covered: CoveredEdges, pill: Boolean): DriverMapLayout {
            val inside = PixelRect(
                left = covered.left,
                top = covered.top,
                width = width - covered.left - covered.right,
                height = height - covered.top - covered.bottom,
            )
            // Edges that leave next to nothing are a mistake in what the car says.
            val clear = if (inside.width < width / 4 || inside.height < height / 4) PixelRect(0, 0, width, height) else inside
            val pillHeight = (clear.height * PILL_HEIGHT).roundToInt()
            val margin = (clear.height * MARGIN).roundToInt()
            val map = if (pill) clear.copy(height = clear.height - pillHeight - 2 * margin) else clear
            return DriverMapLayout(clear, map, pillHeight, margin)
        }
    }
}
