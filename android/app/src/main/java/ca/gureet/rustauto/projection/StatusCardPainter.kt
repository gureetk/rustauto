package ca.gureet.rustauto.projection

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import ca.gureet.rustauto.compositor.CanvasLayer
import java.util.concurrent.atomic.AtomicReference

/**
 * A full-screen card with a title and one status line, shown on the car
 * screen while a car app starts or when it fails, so the driver isn't left
 * looking at a black screen. Painted only when the text changes.
 */
class StatusCardPainter : CanvasLayer.Painter {
    private data class Text(val title: String, val message: String, val problem: Boolean)

    private val text = AtomicReference(Text("rustauto", "", false))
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
        text.set(Text(title, message, problem))
    }

    override fun needsPaint(): Boolean = painted.get() != text.get()

    override fun paint(canvas: Canvas) {
        val current = text.get()
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        canvas.drawColor(BACKGROUND)

        titlePaint.textSize = (h * 0.09f).coerceAtLeast(20f)
        canvas.drawText(fit(current.title, titlePaint, w), w / 2f, h * 0.45f, titlePaint)

        messagePaint.color = if (current.problem) PROBLEM else Color.LTGRAY
        messagePaint.textSize = (h * 0.055f).coerceAtLeast(14f)
        canvas.drawText(fit(current.message, messagePaint, w), w / 2f, h * 0.58f, messagePaint)

        painted.set(current)
    }

    private fun fit(value: String, paint: TextPaint, width: Float): String =
        TextUtils.ellipsize(value, paint, width * 0.9f, TextUtils.TruncateAt.END).toString()

    private companion object {
        val BACKGROUND = Color.rgb(24, 26, 30)
        val PROBLEM = Color.rgb(255, 138, 128)
    }
}
