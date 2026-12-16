package ca.gureet.rustauto.projection

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import ca.gureet.rustauto.compositor.CanvasLayer
import java.util.Locale

/**
 * The Milestone 1 test pattern (colour bars, a running clock, a frame counter
 * and a sweeping bar), painted into a [CanvasLayer] every frame. Used when no
 * car app is chosen, and handy to check the video path on its own.
 */
class TestPatternPainter : CanvasLayer.Painter {
    /** First line of text, e.g. "rustauto  800x480 @ 30fps". Any thread. */
    @Volatile
    var label: String = "rustauto"

    private val startNanos = System.nanoTime()
    private var frameNumber = 0L

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val boxPaint = Paint().apply {
        color = Color.argb(190, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private val progressPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    override fun needsPaint(): Boolean = true

    override fun paint(canvas: Canvas) {
        val elapsedSecs = (System.nanoTime() - startNanos) / 1_000_000_000.0
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        val barWidth = w / COLOUR_BARS.size
        for (i in COLOUR_BARS.indices) {
            barPaint.color = COLOUR_BARS[i]
            val left = i * barWidth
            val right = if (i == COLOUR_BARS.lastIndex) w else (i + 1) * barWidth
            canvas.drawRect(left, 0f, right, h, barPaint)
        }

        // Dark translucent centre banner so the timer and frame count stay legible.
        canvas.drawRect(w * 0.12f, h * 0.22f, w * 0.88f, h * 0.78f, boxPaint)

        val centerX = w * 0.5f
        textPaint.textSize = (h * 0.075f).coerceAtLeast(18f)
        canvas.drawText(label, centerX, h * 0.36f, textPaint)

        textPaint.textSize = (h * 0.18f).coerceAtLeast(36f)
        canvas.drawText(String.format(Locale.US, "%.2f s", elapsedSecs), centerX, h * 0.57f, textPaint)

        textPaint.textSize = (h * 0.09f).coerceAtLeast(22f)
        canvas.drawText(String.format(Locale.US, "Frame #%06d", frameNumber), centerX, h * 0.71f, textPaint)

        // A bar sweeping along the bottom every two seconds makes dropped frames easy to spot.
        val stripHeight = (h * 0.04f).coerceAtLeast(8f)
        val markerWidth = (w * 0.08f).coerceAtLeast(24f)
        val travel = (w - markerWidth).coerceAtLeast(1f)
        val phase = ((elapsedSecs % SWEEP_SECONDS) / SWEEP_SECONDS).toFloat()
        val markerLeft = phase * travel
        canvas.drawRect(markerLeft, h - stripHeight, markerLeft + markerWidth, h, progressPaint)

        frameNumber += 1
    }

    private companion object {
        const val SWEEP_SECONDS = 2.0

        val COLOUR_BARS = intArrayOf(
            Color.rgb(235, 235, 235), // White
            Color.rgb(235, 235, 16), // Yellow
            Color.rgb(16, 235, 235), // Cyan
            Color.rgb(16, 235, 16), // Green
            Color.rgb(235, 16, 235), // Magenta
            Color.rgb(235, 16, 16), // Red
            Color.rgb(16, 16, 235), // Blue
            Color.rgb(16, 16, 16), // Black
        )
    }
}
