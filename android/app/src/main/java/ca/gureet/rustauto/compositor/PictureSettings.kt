package ca.gureet.rustauto.compositor

/**
 * How the user wants the picture on one of the car's screens: how much to
 * leave black at each edge of what the car shows, in percent of its width or
 * height, and how big text and buttons are, in percent of what the car's
 * density gives.
 */
data class PictureSettings(
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val scale: Int = 100,
) {
    /**
     * These settings within their limits. Opposite edges together take at most
     * [MAX_PAIR], so at least half of the screen stays in use each way.
     */
    fun within(): PictureSettings {
        val l = left.coerceIn(0, MAX_EDGE)
        val t = top.coerceIn(0, MAX_EDGE)
        return PictureSettings(
            left = l,
            top = t,
            right = right.coerceIn(0, minOf(MAX_EDGE, MAX_PAIR - l)),
            bottom = bottom.coerceIn(0, minOf(MAX_EDGE, MAX_PAIR - t)),
            scale = scale.coerceIn(MIN_SCALE, MAX_SCALE),
        )
    }

    /**
     * [geometry] with these edges added to the head unit's margins, so that
     * everything is drawn inside them, and its density scaled.
     */
    fun applyTo(geometry: VideoGeometry): VideoGeometry {
        val settings = within()
        if (settings == PictureSettings()) return geometry
        val shown = geometry.content
        fun pixels(percent: Int, size: Int) = (size * percent / 100) and 1.inv()
        val l = pixels(settings.left, shown.width)
        val r = pixels(settings.right, shown.width)
        val t = pixels(settings.top, shown.height)
        val b = pixels(settings.bottom, shown.height)
        return VideoGeometry.fromHeadUnit(
            width = geometry.width,
            height = geometry.height,
            marginWidth = geometry.marginWidth + l + r,
            marginHeight = geometry.marginHeight + t + b,
            dpi = geometry.dpi * settings.scale / 100,
            marginLeft = geometry.marginLeft + l,
            marginTop = geometry.marginTop + t,
        )
    }

    fun encode(): String = "$left,$top,$right,$bottom,$scale"

    companion object {
        const val MAX_EDGE = 40
        const val MAX_PAIR = 50
        const val MIN_SCALE = 70
        const val MAX_SCALE = 150

        /** What [encode] wrote; the whole screen at the car's own size for anything else. */
        fun decode(text: String?): PictureSettings {
            val parts = text?.split(',')?.mapNotNull { it.toIntOrNull() }
            if (parts == null || parts.size != 5) return PictureSettings()
            return PictureSettings(parts[0], parts[1], parts[2], parts[3], parts[4]).within()
        }
    }
}
