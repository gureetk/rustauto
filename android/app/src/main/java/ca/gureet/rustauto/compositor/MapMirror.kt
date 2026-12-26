package ca.gureet.rustauto.compositor

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The size of the surface a car app draws its map into, and the part of it
 * the main screen shows. Usually that's all of it. While another screen shows
 * a copy, the map is made big enough for that screen too, so the copy isn't
 * an enlarged picture; the app is told that only [shown] is visible, so it
 * keeps the vehicle there.
 */
data class MapFrame(val width: Int, val height: Int, val shown: PixelRect) {
    /** [rect], in the main screen's visible area, on the app's surface. */
    fun onMap(rect: PixelRect): PixelRect = rect.copy(left = rect.left + shown.left, top = rect.top + shown.top)

    companion object {
        /** For a main screen of [width] x [height] and a copy of [copyWidth] x [copyHeight]; 0 for no copy. */
        fun of(width: Int, height: Int, copyWidth: Int = 0, copyHeight: Int = 0): MapFrame {
            val w = max(width, copyWidth)
            val h = max(height, copyHeight)
            return MapFrame(w, h, PixelRect((w - width) / 2, (h - height) / 2, width, height))
        }
    }
}

/**
 * The car app's map as the main screen has it, for [MapMirror]: the app's
 * [layer], its size in pixels, and the part of it that nothing covers, where
 * the app keeps the vehicle.
 */
class MapSource(val layer: SurfaceLayer, val width: Int, val height: Int, val clear: PixelRect) {
    /** The part of the map to copy into [width] x [height] pixels ([cropFor]). */
    fun crop(width: Int, height: Int): PixelRect = cropFor(this.width, this.height, clear, width, height)

    companion object {
        /** This far down the clear area goes this far down the copy, so the vehicle and what's ahead both show. */
        private const val VEHICLE_ROW = 0.7f
        private const val COPY_ROW = 0.6f

        /**
         * The part of a [mapWidth] x [mapHeight] map to show in [outWidth] x
         * [outHeight] pixels: that shape, inside the map, with the middle of
         * [clear] in the middle, and the row where apps keep the vehicle, low
         * in [clear], a little below it. It's big enough for all of [clear]
         * and never enlarged, unless the map is too small for that.
         */
        fun cropFor(mapWidth: Int, mapHeight: Int, clear: PixelRect, outWidth: Int, outHeight: Int): PixelRect {
            val w = outWidth.coerceAtLeast(1).toFloat()
            val h = outHeight.coerceAtLeast(1).toFloat()
            val wanted = max(1f, max(clear.width / w, clear.height / h))
            val scale = min(wanted, min(mapWidth / w, mapHeight / h))
            val width = (w * scale).roundToInt().coerceIn(1, mapWidth)
            val height = (h * scale).roundToInt().coerceIn(1, mapHeight)
            return PixelRect(
                left = (clear.left + clear.width / 2 - width / 2).coerceIn(0, mapWidth - width),
                top = (clear.top + clear.height * VEHICLE_ROW - height * COPY_ROW).roundToInt().coerceIn(0, mapHeight - height),
                width = width,
                height = height,
            )
        }
    }
}

/**
 * A copy of the main screen's map for another screen.
 *
 * The map's `SurfaceTexture` belongs to the main [Compositor]'s GL context,
 * so that one draws the copy, into [layer]'s surface ([Compositor.mirrorMap]).
 * The other screen's compositor shows [layer] like any other. Android's
 * buffer queue between them is all the two share, and it drops frames rather
 * than wait, so a slow second screen doesn't hold up the main one.
 */
class MapMirror(val width: Int, val height: Int, dest: PixelRect) {
    private class Copy(width: Int, height: Int, dest: PixelRect) : SurfaceLayer(width, height, dest, statsLabel = "map copy") {
        @Volatile
        var live = false

        override fun shown(): Boolean = visible && live
    }

    private val copy = Copy(width, height, dest)

    /** What the other screen shows: nothing while there's no map ([live]). */
    val layer: SurfaceLayer get() = copy

    /** The other screen is showing, and is to show the map. Any thread. */
    @Volatile
    var wanted = false

    /** There's a map in [layer]. Set by the main compositor. */
    var live: Boolean
        get() = copy.live
        internal set(value) {
            copy.live = value
        }

    /** Frees the surface. Only once the main compositor is closed or no longer has this mirror. */
    fun release() = copy.release()
}
