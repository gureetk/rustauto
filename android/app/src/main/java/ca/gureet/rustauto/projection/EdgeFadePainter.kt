package ca.gureet.rustauto.projection

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Shader
import ca.gureet.rustauto.compositor.CanvasLayer

/**
 * Fades the edges of the driver display's map to black. The car draws its
 * gauges, warning lights and trip figures there, over the map, and they have
 * to stay easy to read. The rest of the picture is left clear.
 */
class EdgeFadePainter : CanvasLayer.Painter {
    @Volatile
    private var stale = true
    private val paint = Paint()

    /** Paint again, for a new size. Any thread. */
    fun repaint() {
        stale = true
    }

    override fun needsPaint(): Boolean = stale

    override fun paint(canvas: Canvas) {
        stale = false
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        val side = w * SIDE
        val end = h * TOP_AND_BOTTOM
        fade(canvas, 0f, 0f, side, 0f)
        fade(canvas, w, 0f, w - side, 0f)
        fade(canvas, 0f, 0f, 0f, end)
        fade(canvas, 0f, h, 0f, h - end)
    }

    /** From black at ([x0], [y0]) to clear at ([x1], [y1]), across the whole canvas. */
    private fun fade(canvas: Canvas, x0: Float, y0: Float, x1: Float, y1: Float) {
        paint.shader = LinearGradient(x0, y0, x1, y1, Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        canvas.drawPaint(paint)
    }

    private companion object {
        /** How much of the width each side's fade takes, and of the height the top's and the bottom's. */
        const val SIDE = 0.15f
        const val TOP_AND_BOTTOM = 0.14f
    }
}
