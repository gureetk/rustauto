package ca.gureet.rustauto.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import ca.gureet.rustauto.compositor.PixelRect
import kotlin.math.max
import kotlin.math.roundToInt

// What every painter draws with: lines of text, and pictures at the size they're shown.

fun PixelRect.toRectF() = RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())

/** The baseline that centres this paint's text in a [height]-pixel line starting at [top]. */
fun Paint.baselineIn(top: Float, height: Float): Float {
    val metrics = fontMetrics
    return top + (height - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
}

/**
 * One line of [value], ellipsized to fit between [left] and [right] and
 * centred vertically in a [height]-pixel line starting at [top].
 */
fun Canvas.drawTextLine(
    paint: TextPaint,
    value: String,
    left: Float,
    right: Float,
    top: Float,
    height: Float,
    center: Boolean = false,
) {
    val width = right - left
    if (width <= 0f || value.isEmpty()) return
    val shown = TextUtils.ellipsize(value, paint, width, TextUtils.TruncateAt.END).toString()
    val x = if (center) left + (width - paint.measureText(shown)) / 2f else left
    drawText(shown, x, paint.baselineIn(top, height), paint)
}

/** One line of [value] in [area], ellipsized to its width and centred vertically. */
fun Canvas.drawTextLine(paint: TextPaint, value: String, area: PixelRect, center: Boolean = false) =
    drawTextLine(paint, value, area.left.toFloat(), area.right.toFloat(), area.top.toFloat(), area.height.toFloat(), center)

/**
 * This picture at most [size] pixels on its longer side, never enlarged. The
 * car screen is painted in software, which can't draw hardware bitmaps, so
 * one of those is copied. Null if that fails.
 */
fun Bitmap.fitWithin(size: Int): Bitmap? {
    val soft = if (config == Bitmap.Config.HARDWARE) copy(Bitmap.Config.ARGB_8888, false) ?: return null else this
    val longest = max(soft.width, soft.height)
    if (longest <= size) return soft
    val scale = size.toFloat() / longest
    return Bitmap.createScaledBitmap(soft, scaled(soft.width, scale), scaled(soft.height, scale), true)
}

/**
 * This at most [size] pixels on its longer side, never enlarged, in a bitmap
 * software drawing can use. Null if there's no picture in it.
 */
fun Drawable.fitWithin(size: Int): Bitmap? =
    if (this is BitmapDrawable) bitmap?.fitWithin(size) else drawnAt(size, enlarge = false)

/** This drawn into a bitmap exactly [size] pixels on its longer side. */
fun Drawable.toBitmap(size: Int): Bitmap = drawnAt(size, enlarge = true)

private fun Drawable.drawnAt(size: Int, enlarge: Boolean): Bitmap {
    val w = intrinsicWidth.takeIf { it > 0 } ?: size
    val h = intrinsicHeight.takeIf { it > 0 } ?: size
    val fit = size.toFloat() / max(w, h)
    val scale = if (enlarge) fit else fit.coerceAtMost(1f)
    val bitmap = Bitmap.createBitmap(scaled(w, scale), scaled(h, scale), Bitmap.Config.ARGB_8888)
    setBounds(0, 0, bitmap.width, bitmap.height)
    draw(Canvas(bitmap))
    return bitmap
}

private fun scaled(length: Int, scale: Float): Int = (length * scale).roundToInt().coerceAtLeast(1)
