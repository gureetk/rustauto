package ca.gureet.rustauto.compositor

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** The part of a layer to draw, in the layer's pixels: [rect] with [corner] pixels cut round. */
data class RoundedRect(val rect: PixelRect, val corner: Int) {
    /**
     * Its outline as x, y pairs, for a triangle fan: the centre, then round
     * from the top left corner and back to where it started. x and y are
     * fractions of a [width] x [height] layer, from its top left.
     */
    fun fan(width: Int, height: Int): FloatArray {
        val points = FloatArray(FAN_POINTS * 2)
        var i = 0
        fun add(x: Float, y: Float) {
            points[i++] = x / width
            points[i++] = y / height
        }
        val r = corner.toFloat()
        add(rect.left + rect.width / 2f, rect.top + rect.height / 2f)
        for (quarter in 0 until 4) {
            val cx = if (quarter == 0 || quarter == 3) rect.left + r else rect.right - r
            val cy = if (quarter < 2) rect.top + r else rect.bottom - r
            for (step in 0..STEPS) {
                val angle = PI + (quarter + step / STEPS.toDouble()) * PI / 2
                add(cx + r * cos(angle).toFloat(), cy + r * sin(angle).toFloat())
            }
        }
        points.copyInto(points, destinationOffset = i, startIndex = 2, endIndex = 4)
        return points
    }

    companion object {
        /** Straight edges per corner: enough to look round. */
        private const val STEPS = 12
        const val FAN_POINTS = 4 * (STEPS + 1) + 2
    }
}
