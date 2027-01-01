package ca.gureet.rustauto.compositor

/** A rectangle in video pixels, origin at the top left. */
data class PixelRect(val left: Int, val top: Int, val width: Int, val height: Int) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height

    /** Whether ([x], [y]) is in it, or within [slop] pixels of its edges. An empty rectangle contains nothing. */
    fun contains(x: Int, y: Int, slop: Int = 0): Boolean =
        width > 0 && height > 0 &&
            x >= left - slop && x < right + slop && y >= top - slop && y < bottom + slop

    /** Whether it and [other] share a pixel, or come within [gap] pixels of each other. */
    fun overlaps(other: PixelRect, gap: Int = 0): Boolean =
        left < other.right + gap && right > other.left - gap && top < other.bottom + gap && bottom > other.top - gap

    /** How far ([x], [y]) is from the centre, squared: for comparing only. */
    private fun distanceToCentre(x: Int, y: Int): Long {
        val dx = (x - (left + width / 2)).toLong()
        val dy = (y - (top + height / 2)).toLong()
        return dx * dx + dy * dy
    }

    companion object {
        /** Of the [items] whose [rectOf] is within [slop] pixels of ([x], [y]), the one whose centre is nearest. */
        fun <T> nearest(items: List<T>, x: Int, y: Int, slop: Int, rectOf: (T) -> PixelRect): T? = items
            .filter { rectOf(it).contains(x, y, slop) }
            .minByOrNull { rectOf(it).distanceToCentre(x, y) }
    }
}

/**
 * The head unit's video stream and the part of it the driver sees.
 *
 * The head unit crops [marginWidth] and [marginHeight] pixels from the stream,
 * [marginLeft] of them on the left and [marginTop] at the top, so everything
 * meant to be seen goes in [content]. [dpi] is the car screen's density, which
 * a car app uses to size text and icons.
 */
data class VideoGeometry(
    val width: Int,
    val height: Int,
    val marginWidth: Int,
    val marginHeight: Int,
    val dpi: Int,
    val marginLeft: Int = marginWidth / 2,
    val marginTop: Int = marginHeight / 2,
) {
    val content: PixelRect
        get() = PixelRect(
            left = marginLeft,
            top = marginTop,
            width = width - marginWidth,
            height = height - marginHeight,
        )

    /** Width of [content] in density-independent pixels. */
    val contentWidthDp: Int get() = content.width * DEFAULT_DPI / dpi

    /** Height of [content] in density-independent pixels. */
    val contentHeightDp: Int get() = content.height * DEFAULT_DPI / dpi

    companion object {
        const val DEFAULT_DPI = 160
        const val MIN_SIZE = 16
        private const val MIN_DPI = 60
        private const val MAX_DPI = 640

        /**
         * Builds a geometry from the head unit's video config, fixing values a
         * head unit could get wrong: sizes below [MIN_SIZE], margins that
         * leave less than [MIN_SIZE] pixels, odd margins, and a missing or
         * absurd dpi. The margins are split evenly unless [marginLeft] and
         * [marginTop] say otherwise.
         */
        fun fromHeadUnit(
            width: Int,
            height: Int,
            marginWidth: Int,
            marginHeight: Int,
            dpi: Int,
            marginLeft: Int = marginWidth / 2,
            marginTop: Int = marginHeight / 2,
        ): VideoGeometry {
            val w = width.coerceAtLeast(MIN_SIZE)
            val h = height.coerceAtLeast(MIN_SIZE)
            val horizontal = evenMargin(marginWidth, w)
            val vertical = evenMargin(marginHeight, h)
            return VideoGeometry(
                width = w,
                height = h,
                marginWidth = horizontal,
                marginHeight = vertical,
                marginLeft = marginLeft.coerceIn(0, horizontal),
                marginTop = marginTop.coerceIn(0, vertical),
                dpi = if (dpi <= 0) DEFAULT_DPI else dpi.coerceIn(MIN_DPI, MAX_DPI),
            )
        }

        private fun evenMargin(margin: Int, size: Int): Int {
            val clamped = margin.coerceIn(0, size - MIN_SIZE)
            return clamped - clamped % 2
        }
    }
}
