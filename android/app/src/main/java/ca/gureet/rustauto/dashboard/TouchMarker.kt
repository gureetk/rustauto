package ca.gureet.rustauto.dashboard

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import ca.gureet.rustauto.compositor.CanvasLayer
import java.util.concurrent.atomic.AtomicReference

/**
 * A debugging aid: a ring and crosshair where rustauto thinks the finger is
 * on the car screen, with the head unit's raw coordinates and what they
 * became, so a car whose taps land off can be lined up ([TouchMode]). It
 * stays while the finger is down and fades out after.
 *
 * GL thread, except [show].
 */
class TouchMarker : CanvasLayer.Painter {
    /** A finger at ([x], [y]) in the shown area's pixels, from the head unit's ([rawX], [rawY]). */
    data class Mark(
        val x: Int,
        val y: Int,
        val rawX: Int,
        val rawY: Int,
        /** How the coordinates were read, such as "auto: scaled". */
        val how: String,
        val down: Boolean,
        /** Pixels per dp. */
        val unit: Float,
        /** When the finger came up (`SystemClock.uptimeMillis()`), for the fade; 0 while it's down. */
        val liftedAt: Long = 0L,
    )

    private val mark = AtomicReference<Mark?>(null)
    private var painted: Mark? = null

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    /** Where the finger is now. Any thread. */
    fun show(next: Mark) {
        mark.set(next)
    }

    override fun needsPaint(): Boolean = mark.get() != painted

    override fun motion(nowMs: Long): CanvasLayer.LayerMotion {
        val m = mark.get() ?: return CanvasLayer.LayerMotion(0f)
        if (m.down || m.liftedAt == 0L) return CanvasLayer.LayerMotion.NONE
        val faded = (nowMs - m.liftedAt - HOLD_MS).toFloat() / FADE_MS
        return CanvasLayer.LayerMotion((1f - faded).coerceIn(0f, 1f))
    }

    override fun paint(canvas: Canvas) {
        val m = mark.get()
        painted = m
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (m == null) return
        val u = m.unit
        val x = m.x.toFloat()
        val y = m.y.toFloat()
        ring.color = if (m.down) COLOR else COLOR_LIFTED
        ring.strokeWidth = 3f * u
        canvas.drawCircle(x, y, 22f * u, ring)
        ring.strokeWidth = 1.5f * u
        canvas.drawLine(x - 36f * u, y, x + 36f * u, y, ring)
        canvas.drawLine(x, y - 36f * u, x, y + 36f * u, ring)
        fill.color = ring.color
        canvas.drawCircle(x, y, 3f * u, fill)

        // The numbers in a dark box beside it, kept on screen.
        val label = "car ${m.rawX},${m.rawY} → ${m.x},${m.y} (${m.how})"
        text.textSize = 14f * u
        text.color = Color.WHITE
        val width = text.measureText(label) + 16f * u
        val height = 26f * u
        var left = x + 28f * u
        var top = y - 28f * u - height
        if (left + width > canvas.width) left = x - 28f * u - width
        if (top < 0f) top = y + 28f * u
        left = left.coerceIn(0f, (canvas.width - width).coerceAtLeast(0f))
        top = top.coerceIn(0f, (canvas.height - height).coerceAtLeast(0f))
        rect.set(left, top, left + width, top + height)
        fill.color = BOX
        canvas.drawRoundRect(rect, 6f * u, 6f * u, fill)
        canvas.drawText(label, left + 8f * u, top + height / 2f - (text.ascent() + text.descent()) / 2f, text)
    }

    private companion object {
        const val COLOR = 0xFFFF2D95.toInt()
        const val COLOR_LIFTED = 0xFFFFB300.toInt()
        const val BOX = 0xCC000000.toInt()
        const val HOLD_MS = 1_500L
        const val FADE_MS = 500L
    }
}
