package ca.gureet.rustauto.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.Log
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Draws a car app's maneuver icons and images. Use each one from a single thread. */
class ManeuverPainter {
    private val glyphStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val path = Path()
    private val rect = RectF()

    /** The app's images drawn at their sizes, so a paint doesn't redraw them. */
    private val images = object : LinkedHashMap<ImageKey, Rendered>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ImageKey, Rendered>): Boolean {
            val drop = size > MAX_CACHED_IMAGES
            if (drop) eldest.value.bitmap.recycle()
            return drop
        }
    }

    /** Draws [step]'s maneuver in [area], over [background]: the app's icon, or an arrow in [color] without one. */
    fun draw(canvas: Canvas, step: StepCard, area: RectF, color: Int, background: Int) {
        val image = step.image
        if (image != null && drawImage(canvas, image, area, color, background)) return
        drawGlyph(canvas, step.glyph, area, color)
    }

    /**
     * Where [step]'s maneuver shows inside a square it's drawn in, as shares
     * of the side: icons have empty edges, not always even. Null if nothing shows.
     */
    fun visible(step: StepCard): RectF? {
        val bitmap = Bitmap.createBitmap(PROBE_PX, PROBE_PX, Bitmap.Config.ARGB_8888)
        val side = PROBE_PX.toFloat()
        draw(Canvas(bitmap), step, RectF(0f, 0f, side, side), Color.WHITE, Color.BLACK)
        val pixels = IntArray(PROBE_PX * PROBE_PX)
        bitmap.getPixels(pixels, 0, PROBE_PX, 0, 0, PROBE_PX, PROBE_PX)
        bitmap.recycle()
        val shown = pixels.indices.filter { Color.alpha(pixels[it]) >= 128 }
        if (shown.isEmpty()) return null
        return RectF(
            shown.minOf { it % PROBE_PX } / side,
            shown.first() / PROBE_PX / side,
            (shown.maxOf { it % PROBE_PX } + 1) / side,
            (shown.last() / PROBE_PX + 1) / side,
        )
    }

    /**
     * Draws [image] fitted and centred in [area], over [background]. A
     * plain grey image (an arrow meant to be tinted) is drawn in [onColor];
     * so is one whose tint wouldn't show on the background. Otherwise the
     * app's tint, or the image as it is. Returns false if it couldn't be drawn.
     */
    fun drawImage(canvas: Canvas, image: AppImage, area: RectF, onColor: Int, background: Int): Boolean {
        val drawable = image.drawable
        val iw = drawable.intrinsicWidth
        val ih = drawable.intrinsicHeight
        val scale = if (iw > 0 && ih > 0) min(area.width() / iw, area.height() / ih) else 1f
        val w = (if (iw > 0) iw * scale else area.width()).roundToInt()
        val h = (if (ih > 0) ih * scale else area.height()).roundToInt()
        if (w <= 0 || h <= 0 || w > MAX_IMAGE_PX || h > MAX_IMAGE_PX) return false
        val key = ImageKey(drawable, w, h)
        val rendered = images[key] ?: try {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            // The main screen and the driver display draw the same images, each on its own thread.
            synchronized(drawable) {
                drawable.setBounds(0, 0, w, h)
                drawable.draw(Canvas(bmp))
            }
            Rendered(bmp, isPlainGrey(bmp)).also { images[key] = it }
        } catch (e: RuntimeException) {
            Log.w(TAG, "couldn't draw the app's image", e)
            return false
        }
        val tint = when {
            image.tint != null -> onBackground(image.tint, background, onColor)
            rendered.plain -> onColor
            else -> null
        }
        imagePaint.colorFilter = tint?.let { PorterDuffColorFilter(it, PorterDuff.Mode.SRC_IN) }
        canvas.drawBitmap(rendered.bitmap, area.centerX() - w / 2f, area.centerY() - h / 2f, imagePaint)
        return true
    }

    /** Equal for the same loaded drawable at the same size. */
    private data class ImageKey(val drawable: Drawable, val width: Int, val height: Int)

    private class Rendered(val bitmap: Bitmap, val plain: Boolean)

    /** Built-in arrows, for when the app's icon is missing or fails to load. */
    private fun drawGlyph(canvas: Canvas, glyph: ManeuverGlyph, area: RectF, color: Int) {
        val s = min(area.width(), area.height())
        val left = area.centerX() - s / 2f
        val top = area.centerY() - s / 2f
        val cx = area.centerX()
        glyphStroke.color = color
        glyphStroke.strokeWidth = s * 0.12f
        glyphFill.color = color
        val head = s * 0.17f
        path.reset()
        when (glyph.shape) {
            ManeuverGlyph.Shape.ARROW -> {
                val angle = glyph.angle.coerceIn(-170, 170)
                val radians = Math.toRadians(angle.toDouble())
                val dx = sin(radians).toFloat()
                val dy = -cos(radians).toFloat()
                // Sharper turns bend higher up so the arrow stays in the box.
                val bend = top + s * (0.58f - 0.22f * (max(0, abs(angle) - 90) / 80f))
                val length = s * 0.28f
                val endX = cx + dx * length
                val endY = bend + dy * length
                path.moveTo(cx, top + s * 0.95f)
                path.lineTo(cx, bend)
                path.lineTo(endX, endY)
                canvas.drawPath(path, glyphStroke)
                drawArrowHead(canvas, endX, endY, dx, dy, head)
            }
            ManeuverGlyph.Shape.U_TURN -> {
                val side = if (glyph.angle < 0) -1f else 1f
                val radius = s * 0.18f
                val startX = cx - side * radius
                val endX = cx + side * radius
                val arcY = top + s * 0.38f
                path.moveTo(startX, top + s * 0.95f)
                path.lineTo(startX, arcY)
                rect.set(cx - radius, arcY - radius, cx + radius, arcY + radius)
                // Over the top: from the right side for a left U-turn, from the left for a right one.
                path.arcTo(rect, if (side < 0) 0f else 180f, 180f * side)
                path.lineTo(endX, top + s * 0.6f)
                canvas.drawPath(path, glyphStroke)
                drawArrowHead(canvas, endX, top + s * 0.6f, 0f, 1f, head)
            }
            ManeuverGlyph.Shape.ROUNDABOUT -> {
                val radius = s * 0.17f
                val cy = top + s * 0.42f
                val ring = Paint(glyphStroke).apply { strokeWidth = s * 0.07f }
                canvas.drawCircle(cx, cy, radius, ring)
                canvas.drawLine(cx, top + s * 0.95f, cx, cy + radius, glyphStroke)
                val radians = Math.toRadians(glyph.angle.toDouble())
                val dx = sin(radians).toFloat()
                val dy = -cos(radians).toFloat()
                val startX = cx + dx * radius
                val startY = cy + dy * radius
                val endX = startX + dx * s * 0.14f
                val endY = startY + dy * s * 0.14f
                canvas.drawLine(startX, startY, endX, endY, glyphStroke)
                drawArrowHead(canvas, endX, endY, dx, dy, head)
            }
            ManeuverGlyph.Shape.DESTINATION -> {
                val cy = top + s * 0.38f
                val radius = s * 0.22f
                path.moveTo(cx, top + s * 0.95f)
                path.lineTo(cx - radius * 0.75f, cy + radius * 0.65f)
                path.lineTo(cx + radius * 0.75f, cy + radius * 0.65f)
                path.close()
                canvas.drawPath(path, glyphFill)
                canvas.drawCircle(cx, cy, radius, glyphFill)
                val hole = Paint(glyphFill).apply { this.color = Color.BLACK; alpha = 160 }
                canvas.drawCircle(cx, cy, radius * 0.38f, hole)
            }
        }
    }

    /** A filled triangle whose base centre is at ([x], [y]), pointing along ([dx], [dy]). */
    private fun drawArrowHead(canvas: Canvas, x: Float, y: Float, dx: Float, dy: Float, size: Float) {
        val half = size * 0.85f
        val head = Path()
        head.moveTo(x + dx * size, y + dy * size)
        head.lineTo(x - dy * half, y + dx * half)
        head.lineTo(x + dy * half, y - dx * half)
        head.close()
        canvas.drawPath(head, glyphFill)
    }

    companion object {
        private const val TAG = "rustauto"
        private const val MAX_IMAGE_PX = 2048
        private const val PROBE_PX = 96
        private const val MAX_CACHED_IMAGES = 6

        private fun opaque(color: Int): Int = color or (0xFF shl 24)

        private fun luminance(color: Int): Float =
            (0.2126f * Color.red(color) + 0.7152f * Color.green(color) + 0.0722f * Color.blue(color)) / 255f

        /** [color] made opaque, or [fallback] if it would be hard to see on [background]. */
        fun onBackground(color: Int, background: Int, fallback: Int): Int {
            val solid = opaque(color)
            return if (abs(luminance(solid) - luminance(background)) < 0.35f) fallback else solid
        }

        /**
         * True for an image whose visible pixels are one grey, like an untinted
         * black or white icon. White beside a darker grey isn't: lane images
         * light the lanes to take that way.
         */
        private fun isPlainGrey(bitmap: Bitmap): Boolean {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            var count = 0
            var chroma = 0f
            var light = 0
            var dim = 0
            for (p in pixels) {
                if (Color.alpha(p) < 128) continue
                count++
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                chroma += (max(r, max(g, b)) - min(r, min(g, b))) / 255f
                val luminance = luminance(p)
                if (luminance > 0.85f) light++ else if (luminance in 0.3f..0.7f) dim++
            }
            if (count == 0) return false
            val twoTone = min(light, dim) > count * 0.05f
            return chroma / count < 0.15f && !twoTone
        }
    }
}
