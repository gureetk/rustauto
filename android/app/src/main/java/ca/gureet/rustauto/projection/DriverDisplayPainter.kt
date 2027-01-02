package ca.gureet.rustauto.projection

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import ca.gureet.rustauto.compositor.CanvasLayer
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * The test picture for the driver display: a grid with its pixel coordinates,
 * so that a photo shows which part of the picture the car leaves visible, and
 * in the middle, where cars keep their own gauges away, a clock that shows
 * the picture is live and [lines] that say what is being tried.
 *
 * With [map] it's only what goes behind the map: black, with
 * [noMap] in the middle, where the map covers it once there is one.
 */
class DriverDisplayPainter(private val title: String, noMap: String) : CanvasLayer.Painter {
    /** What to say where the map will go. Any thread. */
    @Volatile
    var noMap: String = noMap
        set(value) {
            if (value != field) {
                field = value
                stale = true
            }
        }

    /** What is being tried. Any thread. */
    @Volatile
    var lines: List<String> = emptyList()
        set(value) {
            field = value
            stale = true
        }

    /** Paint what goes behind the map instead of the test picture. Any thread. */
    @Volatile
    var map: Boolean = false
        set(value) {
            if (value != field) {
                field = value
                stale = true
            }
        }

    @Volatile
    private var stale = true
    private var paintedSecond = -1

    private val gridPaint = Paint().apply {
        color = Color.rgb(60, 90, 130)
        strokeWidth = 2f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(150, 180, 220)
        typeface = Typeface.MONOSPACE
    }
    private val boxPaint = Paint().apply { color = BACKGROUND }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }

    /** Paint again even if nothing on the picture changed. Any thread. */
    fun repaint() {
        stale = true
    }

    override fun needsPaint(): Boolean = stale || (!map && LocalTime.now().second != paintedSecond)

    override fun paint(canvas: Canvas) {
        stale = false
        val now = LocalTime.now()
        paintedSecond = now.second
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        val scale = minOf(w / DESIGN_WIDTH, h / DESIGN_HEIGHT)

        if (map) {
            canvas.drawColor(Color.BLACK)
            textPaint.textSize = 40f * scale
            val room = w * MESSAGE_WIDTH
            val width = textPaint.measureText(noMap)
            if (width > room) textPaint.textSize *= room / width
            canvas.drawText(noMap, w / 2f, h / 2f, textPaint)
            return
        }

        canvas.drawColor(BACKGROUND)
        labelPaint.textSize = 22f * scale
        for (x in 0..canvas.width step GRID) {
            canvas.drawLine(x.toFloat(), 0f, x.toFloat(), h, gridPaint)
        }
        for (y in 0..canvas.height step GRID) {
            canvas.drawLine(0f, y.toFloat(), w, y.toFloat(), gridPaint)
        }
        for (x in 0 until canvas.width step GRID * 2) {
            for (y in 0 until canvas.height step GRID) {
                canvas.drawText("$x,$y", x + 6f, y + labelPaint.textSize + 2f, labelPaint)
            }
        }

        val centreX = w / 2f
        val centreY = h / 2f
        canvas.drawRect(
            centreX - BOX_WIDTH / 2 * scale,
            centreY - BOX_HEIGHT / 2 * scale,
            centreX + BOX_WIDTH / 2 * scale,
            centreY + BOX_HEIGHT / 2 * scale,
            boxPaint,
        )
        var baseline = centreY - 100f * scale
        fun line(text: String, size: Float, gap: Float) {
            textPaint.textSize = size * scale
            canvas.drawText(text, centreX, baseline, textPaint)
            baseline += gap * scale
        }
        line(title, 48f, 115f)
        line(now.format(CLOCK), 110f, 70f)
        for (text in lines) line(text, 36f, 50f)
    }

    private companion object {
        /** The picture the sizes here are for; others scale. */
        const val DESIGN_WIDTH = 1920f
        const val DESIGN_HEIGHT = 720f
        const val BOX_WIDTH = 700f
        const val BOX_HEIGHT = 340f
        const val GRID = 100

        /** How much of the width a message may take: cars keep their gauges beside it. */
        const val MESSAGE_WIDTH = 0.36f
        val BACKGROUND = Color.rgb(12, 24, 44)
        val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    }
}
