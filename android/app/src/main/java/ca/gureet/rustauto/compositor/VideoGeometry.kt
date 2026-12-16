package ca.gureet.rustauto.compositor

/** A rectangle in video pixels, origin at the top left. */
data class PixelRect(val left: Int, val top: Int, val width: Int, val height: Int) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height
}

/**
 * The head unit's video stream and the part of it the driver sees.
 *
 * The head unit crops [marginWidth] and [marginHeight] pixels from the stream,
 * half on each side, so everything meant to be seen goes in [content]. [dpi]
 * is the car screen's density, which a car app uses to size text and icons.
 */
data class VideoGeometry(
    val width: Int,
    val height: Int,
    val marginWidth: Int,
    val marginHeight: Int,
    val dpi: Int,
) {
    val content: PixelRect
        get() = PixelRect(
            left = marginWidth / 2,
            top = marginHeight / 2,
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
         * absurd dpi.
         */
        fun fromHeadUnit(width: Int, height: Int, marginWidth: Int, marginHeight: Int, dpi: Int): VideoGeometry {
            val w = width.coerceAtLeast(MIN_SIZE)
            val h = height.coerceAtLeast(MIN_SIZE)
            return VideoGeometry(
                width = w,
                height = h,
                marginWidth = evenMargin(marginWidth, w),
                marginHeight = evenMargin(marginHeight, h),
                dpi = if (dpi <= 0) DEFAULT_DPI else dpi.coerceIn(MIN_DPI, MAX_DPI),
            )
        }

        private fun evenMargin(margin: Int, size: Int): Int {
            val clamped = margin.coerceIn(0, size - MIN_SIZE)
            return clamped - clamped % 2
        }
    }
}
