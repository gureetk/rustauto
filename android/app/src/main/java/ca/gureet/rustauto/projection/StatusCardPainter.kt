package ca.gureet.rustauto.projection

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import java.util.concurrent.atomic.AtomicReference

/**
 * A full-screen card with a title and one status line, shown on the car
 * screen while a car app starts or when it fails, so the driver isn't left
 * looking at a black screen. Painted only when the text changes.
 */
class StatusCardPainter : CanvasLayer.Painter {
    private data class Text(val title: String, val message: String, val problem: Boolean, val area: PixelRect?)

    private val text = AtomicReference(Text("rustauto", "", false, null))
    private val painted = AtomicReference<Text?>(null)

    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val messagePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    /** Sets what the card says. Any thread. */
    fun show(title: String, message: String, problem: Boolean = false) {
        text.updateAndGet { it.copy(title = title, message = message, problem = problem) }
    }

    /** Centres the text in [area] (the map, beside rustauto's rail and player); null for the whole card. */
    fun setArea(area: PixelRect?) {
        text.updateAndGet { it.copy(area = area) }
    }

    override fun needsPaint(): Boolean = painted.get() != text.get()

    override fun paint(canvas: Canvas) {
        val current = text.get()
        canvas.drawColor(BACKGROUND)
        val area = current.area
        val left = area?.left?.toFloat() ?: 0f
        val top = area?.top?.toFloat() ?: 0f
        val w = area?.width?.toFloat() ?: canvas.width.toFloat()
        val h = area?.height?.toFloat() ?: canvas.height.toFloat()
        val cx = left + w / 2f

        titlePaint.textSize = (h * 0.09f).coerceAtLeast(20f)
        canvas.drawText(fit(current.title, titlePaint, w), cx, top + h * 0.45f, titlePaint)

        messagePaint.color = if (current.problem) PROBLEM else Color.LTGRAY
        messagePaint.textSize = (h * 0.055f).coerceAtLeast(14f)
        canvas.drawText(fit(current.message, messagePaint, w), cx, top + h * 0.58f, messagePaint)

        painted.set(current)
    }

    private fun fit(value: String, paint: TextPaint, width: Float): String =
        TextUtils.ellipsize(value, paint, width * 0.9f, TextUtils.TruncateAt.END).toString()

    private companion object {
        val BACKGROUND = Color.rgb(24, 26, 30)
        val PROBLEM = Color.rgb(255, 138, 128)
    }
}
