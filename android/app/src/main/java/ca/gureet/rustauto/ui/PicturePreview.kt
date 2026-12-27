package ca.gureet.rustauto.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import ca.gureet.rustauto.R
import ca.gureet.rustauto.compositor.PictureSettings

/**
 * A small drawing of a car screen [screenWidth] x [screenHeight] with the part
 * [settings] leaves the picture in it.
 */
@SuppressLint("ViewConstructor") // Only made in code.
class PicturePreview(
    context: Context,
    private val screenWidth: Int,
    private val screenHeight: Int,
    settings: PictureSettings,
) : View(context) {
    var settings = settings
        set(value) {
            field = value
            invalidate()
        }

    private val screen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() }
    private val picture = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.ra_primary)
    }
    private val words = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.ra_on_primary)
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
    }
    private val rect = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val inner = width - paddingLeft - paddingRight
        val wanted = inner * screenHeight / screenWidth.coerceAtLeast(1)
        // A tall screen is drawn narrower rather than filling the phone.
        val most = (MAX_HEIGHT_DP * resources.displayMetrics.density).toInt()
        setMeasuredDimension(width, minOf(wanted, most) + paddingTop + paddingBottom)
    }

    @SuppressLint("DrawAllocation") // One label, redrawn only as a slider moves.
    override fun onDraw(canvas: Canvas) {
        val height = (this.height - paddingTop - paddingBottom).toFloat()
        val drawn = minOf((width - paddingLeft - paddingRight).toFloat(), height * screenWidth / screenHeight)
        val left = (width - drawn) / 2f
        val top = paddingTop.toFloat()
        val corner = 8f * resources.displayMetrics.density
        rect.set(left, top, left + drawn, top + height)
        canvas.drawRoundRect(rect, corner, corner, screen)
        val s = settings.within()
        rect.set(
            left + drawn * s.left / 100f,
            top + height * s.top / 100f,
            left + drawn * (100 - s.right) / 100f,
            top + height * (100 - s.bottom) / 100f,
        )
        canvas.drawRoundRect(rect, corner / 2, corner / 2, picture)
        val label = context.getString(
            R.string.picture_preview_size,
            (screenWidth * (100 - s.left - s.right) / 100),
            (screenHeight * (100 - s.top - s.bottom) / 100),
        )
        canvas.drawText(label, rect.centerX(), rect.centerY() - (words.ascent() + words.descent()) / 2, words)
    }

    private companion object {
        const val MAX_HEIGHT_DP = 260
    }
}
