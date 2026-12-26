package ca.gureet.rustauto.projection

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.text.TextPaint
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.overlay.Eta
import ca.gureet.rustauto.theme.toRectF

/**
 * Time left, distance left and arrival time in one small pill on the driver
 * display ("9 min · 3.9 km · 07:43"). Draws nothing without a route.
 */
class ArrivalPillPainter : CanvasLayer.Painter {
    private data class Content(val eta: Eta, val layout: DriverMapLayout)

    @Volatile
    private var content: Content? = null

    @Volatile
    private var stale = true

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = BACKGROUND }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, 600, false) }

    /** Shows [eta] where [layout] puts it, or nothing if either is null. Any thread. */
    fun show(eta: Eta?, layout: DriverMapLayout?) {
        val next = if (eta == null || layout == null) null else Content(eta, layout)
        if (next == content) return
        content = next
        stale = true
    }

    /** Paint again, for a new size. Any thread. */
    fun repaint() {
        stale = true
    }

    override fun needsPaint(): Boolean = stale

    override fun paint(canvas: Canvas) {
        stale = false
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val (eta, layout) = content ?: return
        val parts = parts(eta)
        if (parts.isEmpty()) return
        text.textSize = layout.pillHeight * TEXT_SIZE
        val whole = text.measureText(parts.joinToString("") { it.first })
        val pill = layout.pill(whole.toInt() + 1)
        canvas.drawRoundRect(pill.toRectF(), pill.height / 2f, pill.height / 2f, fill)
        // Text too long for the pill is squeezed to fit.
        val room = pill.width - pill.height
        if (whole > room) text.textSize *= room / whole
        val metrics = text.fontMetrics
        val baseline = pill.top + pill.height / 2f - (metrics.ascent + metrics.descent) / 2f
        var x = pill.left + pill.height / 2f
        for ((part, color) in parts) {
            text.color = color
            canvas.drawText(part, x, baseline, text)
            x += text.measureText(part)
        }
    }

    companion object {
        private const val TEXT_SIZE = 0.6f
        private const val BACKGROUND = 0xE61B1D22.toInt()
        private const val MIN_LUMA = 90
        private const val SEPARATOR = " \u00b7 "

        /** The pill's pieces of text with their colours: the time in the traffic's, the rest white. */
        internal fun parts(eta: Eta): List<Pair<String, Int>> = listOfNotNull(
            eta.remainingTime?.let { it to (eta.timeColor?.let(::readable) ?: WHITE) },
            eta.remainingDistance?.let { it to WHITE },
            eta.arrival?.let { it to WHITE },
        ).filter { it.first.isNotBlank() }
            .flatMapIndexed { i, part -> if (i == 0) listOf(part) else listOf(SEPARATOR to WHITE, part) }

        /** The app's [color], or white if it's too dark for the pill: apps pick them for light cards too. */
        private fun readable(color: Int): Int {
            val luma = ((color shr 16 and 0xFF) * 30 + (color shr 8 and 0xFF) * 59 + (color and 0xFF) * 11) / 100
            return if (luma < MIN_LUMA) WHITE else color or OPAQUE
        }

        private const val WHITE = -1
        private const val OPAQUE = 0xFF shl 24
    }
}
