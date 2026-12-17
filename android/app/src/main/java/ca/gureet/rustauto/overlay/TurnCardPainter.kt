package ca.gureet.rustauto.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.WidgetCards
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Draws the navigation card ([NavDisplay]) at the places [OverlayLayout]
 * gives, as one widget card: the turn block on the theme's turn card colour,
 * the "Then" row and lanes on the card, and the ETA in a tonal block. Part of
 * the car screen's dashboard ([ca.gureet.rustauto.dashboard.DashboardPainter]),
 * which calls it on the compositor's GL thread.
 */
class TurnCardPainter {
    private val cards = WidgetCards()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val glyphStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val path = Path()
    private val rect = RectF()
    private val medium = Typeface.create(Typeface.DEFAULT, 500, false)
    private val semibold = Typeface.create(Typeface.DEFAULT, 600, false)
    private val bold = Typeface.create(Typeface.DEFAULT, 700, false)

    /** The app's images drawn at their sizes, so a paint doesn't redraw them. */
    private val images = object : LinkedHashMap<ImageKey, Rendered>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ImageKey, Rendered>): Boolean {
            val drop = size > MAX_CACHED_IMAGES
            if (drop) eldest.value.bitmap.recycle()
            return drop
        }
    }

    /** Draws [display] laid out by [layout] in [theme] over whatever [canvas] holds. */
    fun draw(canvas: Canvas, display: NavDisplay, layout: OverlayLayout, theme: CarTheme, opacity: Float = 1f) {
        try {
            paintCards(canvas, display, layout, theme, opacity)
        } catch (e: RuntimeException) {
            // A bad image or text from the app must not stop the video.
            Log.w(TAG, "turn card paint failed", e)
        }
    }

    private fun paintCards(canvas: Canvas, display: NavDisplay, layout: OverlayLayout, theme: CarTheme, opacity: Float) {
        val frame = layout.frame ?: return
        val seeThrough = opacity < 1f
        // The card follows the setting; the turn block keeps at least BLOCK_MIN_OPACITY so it reads in sunlight.
        val cardAlpha = (opacity.coerceIn(0f, 1f) * 255f).roundToInt()
        val blockAlpha = (opacity.coerceIn(BLOCK_MIN_OPACITY, 1f) * 255f).roundToInt()
        if (seeThrough) {
            // No shadow, and the backgrounds part transparent; the arrow and text stay solid.
            fill.color = withAlpha(theme.surface, cardAlpha)
            val c = layout.px(OverlayLayout.CORNER_DP)
            canvas.drawRoundRect(rectOf(frame), c, c, fill)
        } else {
            cards.draw(canvas, rectOf(frame), layout.px(OverlayLayout.CORNER_DP), theme, layout.px(1f))
        }
        val corner = layout.px(OverlayLayout.BLOCK_CORNER_DP)

        val guidance = display.guidance
        val card = layout.turnCard
        if (card != null && guidance != null) {
            fill.color = if (seeThrough) withAlpha(theme.turnCard, blockAlpha) else theme.turnCard
            canvas.drawRoundRect(rectOf(card), corner, corner, fill)
            when (guidance) {
                is Guidance.Routing -> {
                    drawRouting(canvas, guidance, card, layout, theme)
                    layout.nextStrip?.let { strip -> guidance.next?.let { drawNext(canvas, it, strip, layout, theme) } }
                    layout.lanes?.let { strip -> guidance.lanes?.let { drawLanes(canvas, it, strip, layout, theme) } }
                }
                is Guidance.Message -> drawMessage(canvas, guidance, card, layout, theme)
            }
        }

        val etaRect = layout.eta
        val eta = display.eta
        if (etaRect != null && eta != null) {
            fill.color = if (seeThrough) withAlpha(theme.surfaceTonal, cardAlpha) else theme.surfaceTonal
            canvas.drawRoundRect(rectOf(etaRect), corner, corner, fill)
            val end = layout.end
            val textArea = if (end != null) PixelRect(etaRect.left, etaRect.top, end.left - etaRect.left + layout.px(8f).roundToInt(), etaRect.height) else etaRect
            drawEta(canvas, eta, textArea, layout, theme)
            end?.let { drawEnd(canvas, it, layout, theme) }
        }
    }

    /** The app's End navigation button: an X in the theme's error colour, as in the design. */
    private fun drawEnd(canvas: Canvas, area: PixelRect, layout: OverlayLayout, theme: CarTheme) {
        val cx = area.left + area.width / 2f
        val cy = area.top + area.height / 2f
        val half = layout.px(8f)
        glyphStroke.color = theme.error
        glyphStroke.strokeWidth = layout.px(2.5f)
        canvas.drawLine(cx - half, cy - half, cx + half, cy + half, glyphStroke)
        canvas.drawLine(cx - half, cy + half, cx + half, cy - half, glyphStroke)
    }

    /** The maneuver icon, then the distance in big type over the road. */
    private fun drawRouting(canvas: Canvas, routing: Guidance.Routing, card: PixelRect, layout: OverlayLayout, theme: CarTheme) {
        val color = theme.onTurnCard
        val inset = layout.px(14f)
        val step = routing.current
        if (routing.loading || step == null) {
            text.typeface = medium
            text.textSize = layout.px(OverlayLayout.ROAD_TEXT_DP)
            text.color = color
            val label = if (routing.loading) "Loading route…" else "Follow the route"
            val textLayout = fitText(listOf(label), (card.width - 2 * inset).roundToInt(), 2) ?: return
            drawLayout(canvas, textLayout, card.left + inset, card.top + (card.height - textLayout.height) / 2f)
            return
        }

        val icon = layout.px(OverlayLayout.ICON_DP)
        rect.set(card.left + inset, card.top + (card.height - icon) / 2f, card.left + inset + icon, card.top + (card.height + icon) / 2f)
        drawManeuver(canvas, step, rect, color, theme.turnCard)

        val textLeft = rect.right + layout.px(12f)
        val textWidth = (card.right - inset - textLeft).roundToInt()
        if (textWidth <= 0) return
        val distanceLine = if (step.distance != null) layout.px(OverlayLayout.DISTANCE_LINE_DP) else 0f
        // One line of road under a distance; up to three on their own.
        val roadLines = if (step.distance != null) 1 else 3

        text.typeface = medium
        text.textSize = layout.px(OverlayLayout.ROAD_TEXT_DP)
        text.color = color
        val road = fitText(step.text, textWidth, roadLines)
        val block = distanceLine + (road?.height ?: 0)
        var y = card.top + max(0f, (card.height - block) / 2f)

        step.distance?.let { distance ->
            text.typeface = bold
            text.textSize = layout.px(OverlayLayout.DISTANCE_TEXT_DP)
            text.color = color
            drawText(canvas, distance, textLeft, textLeft + textWidth, y, distanceLine)
            y += distanceLine
        }
        if (road != null) {
            text.typeface = medium
            drawLayout(canvas, road, textLeft, y)
        }
    }

    /** "Then", the next maneuver's icon and its road, on the card. */
    private fun drawNext(canvas: Canvas, step: StepCard, strip: PixelRect, layout: OverlayLayout, theme: CarTheme) {
        val left = strip.left + layout.px(10f)
        text.typeface = medium
        text.textSize = layout.px(OverlayLayout.NEXT_LABEL_DP)
        text.color = theme.onSurfaceVariant
        val label = "Then"
        drawText(canvas, label, left, strip.right.toFloat(), strip.top.toFloat(), strip.height.toFloat())

        val icon = layout.px(OverlayLayout.NEXT_ICON_DP)
        val iconLeft = left + text.measureText(label) + layout.px(10f)
        val centerY = strip.top + strip.height / 2f
        rect.set(iconLeft, centerY - icon / 2f, iconLeft + icon, centerY + icon / 2f)
        drawManeuver(canvas, step, rect, theme.onSurface, theme.surface)

        val value = step.text.lastOrNull() ?: return
        text.typeface = medium
        text.textSize = layout.px(OverlayLayout.NEXT_TEXT_DP)
        text.color = theme.onSurface
        drawText(canvas, value, rect.right + layout.px(10f), strip.right - layout.px(10f), strip.top.toFloat(), strip.height.toFloat())
    }

    private fun drawLanes(canvas: Canvas, image: AppImage, strip: PixelRect, layout: OverlayLayout, theme: CarTheme) {
        val pad = layout.px(10f)
        val height = layout.px(OverlayLayout.LANES_IMAGE_DP)
        val centerY = strip.top + strip.height / 2f
        rect.set(strip.left + pad, centerY - height / 2f, strip.right - pad, centerY + height / 2f)
        drawImage(canvas, image, rect, theme.onSurface, theme.surface)
    }

    private fun drawMessage(canvas: Canvas, message: Guidance.Message, card: PixelRect, layout: OverlayLayout, theme: CarTheme) {
        val color = theme.onTurnCard
        val inset = layout.px(14f)
        var textLeft = card.left + inset
        val image = message.image
        if (image != null) {
            val icon = layout.px(OverlayLayout.ICON_DP)
            rect.set(textLeft, card.top + (card.height - icon) / 2f, textLeft + icon, card.top + (card.height + icon) / 2f)
            if (drawImage(canvas, image, rect, color, theme.turnCard)) textLeft = rect.right + layout.px(12f)
        }
        val width = (card.right - inset - textLeft).roundToInt()
        if (width <= 0) return

        text.typeface = semibold
        text.textSize = layout.px(OverlayLayout.ROAD_TEXT_DP)
        text.color = color
        val title = fitText(message.title, width, 2)
        text.typeface = Typeface.DEFAULT
        text.textSize = layout.px(OverlayLayout.ETA_DETAIL_TEXT_DP + 1f)
        text.color = (color and 0x00FFFFFF) or (0xC7 shl 24)
        val body = fitText(message.text, width, if (title == null) 3 else 1)

        val block = (title?.height ?: 0) + (body?.height ?: 0)
        var y = card.top + max(layout.px(8f), (card.height - block) / 2f)
        if (title != null) {
            drawLayout(canvas, title, textLeft, y)
            y += title.height
        }
        if (body != null) drawLayout(canvas, body, textLeft, y)
    }

    /**
     * Time left in big type, then distance and arrival under it. Times are in
     * the accent, or the app's traffic colour when it gives one.
     */
    private fun drawEta(canvas: Canvas, eta: Eta, area: PixelRect, layout: OverlayLayout, theme: CarTheme) {
        val left = area.left + layout.px(16f)
        val right = area.right - layout.px(16f)
        if (right <= left) return

        val primary = eta.remainingTime ?: eta.arrival ?: eta.remainingDistance ?: return
        val rest = when (primary) {
            eta.remainingTime -> listOfNotNull(eta.remainingDistance, eta.arrival)
            eta.arrival -> listOfNotNull(eta.remainingDistance)
            else -> emptyList()
        }
        val timeLine = layout.px(OverlayLayout.ETA_TIME_LINE_DP)
        val detailLine = if (rest.isEmpty()) 0f else layout.px(OverlayLayout.ETA_DETAIL_LINE_DP)
        val top = area.top + (area.height - timeLine - detailLine) / 2f

        text.typeface = bold
        text.textSize = layout.px(OverlayLayout.ETA_TIME_TEXT_DP)
        text.color = (if (primary == eta.remainingTime) eta.timeColor else null)?.let { onBackground(it, theme.surfaceTonal, theme.accent) }
            ?: theme.accent
        drawText(canvas, primary, left, right, top, timeLine)
        if (rest.isEmpty()) return

        text.typeface = medium
        text.textSize = layout.px(OverlayLayout.ETA_DETAIL_TEXT_DP)
        text.color = theme.onSurfaceVariant
        drawText(canvas, rest.joinToString(" · "), left, right, top + timeLine, detailLine)
    }

    /** One line of [value] in the current [text] style, ellipsized to [left]..[right], centred in a [height] line at [top]. */
    private fun drawText(canvas: Canvas, value: String, left: Float, right: Float, top: Float, height: Float) {
        val width = right - left
        if (width <= 0f || value.isEmpty()) return
        val shown = ellipsize(value, width)
        val metrics = text.fontMetrics
        val baseline = top + (height - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
        canvas.drawText(shown, left, baseline, text)
    }

    private fun drawManeuver(canvas: Canvas, step: StepCard, area: RectF, color: Int, background: Int) {
        val image = step.image
        if (image != null && drawImage(canvas, image, area, color, background)) return
        drawGlyph(canvas, step.glyph, area, color)
    }

    /**
     * Draws [image] fitted and centred in [area], over [background]. A
     * colourless image (an arrow meant to be tinted) is drawn in [onColor];
     * so is one whose tint wouldn't show on the background. Otherwise the
     * app's tint, or the image as it is. Returns false if it couldn't be drawn.
     */
    private fun drawImage(canvas: Canvas, image: AppImage, area: RectF, onColor: Int, background: Int): Boolean {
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
            drawable.setBounds(0, 0, w, h)
            drawable.draw(Canvas(bmp))
            Rendered(bmp, isColourless(bmp)).also { images[key] = it }
        } catch (e: RuntimeException) {
            Log.w(TAG, "couldn't draw the app's image", e)
            return false
        }
        val tint = when {
            image.tint != null -> onBackground(image.tint, background, onColor)
            rendered.colourless -> onColor
            else -> null
        }
        imagePaint.colorFilter = tint?.let { PorterDuffColorFilter(it, PorterDuff.Mode.SRC_IN) }
        canvas.drawBitmap(rendered.bitmap, area.centerX() - w / 2f, area.centerY() - h / 2f, imagePaint)
        return true
    }

    /** Equal for the same loaded drawable at the same size. */
    private data class ImageKey(val drawable: Drawable, val width: Int, val height: Int)

    private class Rendered(val bitmap: Bitmap, val colourless: Boolean)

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

    /**
     * Lays out the first of [variants] that fits in [maxLines] lines of
     * [width] pixels with the current [text] style, or the last (shortest)
     * one ellipsized. Null when there's nothing to show.
     */
    private fun fitText(variants: List<String>, width: Int, maxLines: Int): StaticLayout? {
        if (variants.isEmpty() || width <= 0) return null
        val paint = TextPaint(text)
        for (value in variants) {
            val layout = staticLayout(value, paint, width, maxLines)
            if (!isEllipsized(layout)) return layout
        }
        return staticLayout(variants.last(), paint, width, maxLines)
    }

    private fun staticLayout(value: String, paint: TextPaint, width: Int, maxLines: Int): StaticLayout =
        StaticLayout.Builder.obtain(value, 0, value.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

    private fun isEllipsized(layout: StaticLayout): Boolean =
        (0 until layout.lineCount).any { layout.getEllipsisCount(it) > 0 }

    private fun drawLayout(canvas: Canvas, layout: StaticLayout, x: Float, y: Float) {
        canvas.save()
        canvas.translate(x, y)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun ellipsize(value: String, width: Float): String =
        TextUtils.ellipsize(value, text, width, TextUtils.TruncateAt.END).toString()

    private fun rectOf(r: PixelRect) = RectF(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())

    private companion object {
        /** The turn block stays at least this opaque however see-through the card is. */
        const val BLOCK_MIN_OPACITY = 0.8f

        fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)

        const val TAG = "rustauto"
        const val MAX_IMAGE_PX = 2048
        const val MAX_CACHED_IMAGES = 6

        fun opaque(color: Int): Int = color or (0xFF shl 24)

        fun luminance(color: Int): Float =
            (0.2126f * Color.red(color) + 0.7152f * Color.green(color) + 0.0722f * Color.blue(color)) / 255f

        /** [color] made opaque, or [fallback] if it would be hard to see on [background]. */
        fun onBackground(color: Int, background: Int, fallback: Int): Int {
            val solid = opaque(color)
            return if (abs(luminance(solid) - luminance(background)) < 0.35f) fallback else solid
        }

        /** True for an image whose visible pixels are grey, like an untinted black or white icon. */
        fun isColourless(bitmap: Bitmap): Boolean {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            var count = 0
            var chroma = 0f
            for (p in pixels) {
                if (Color.alpha(p) < 128) continue
                count++
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                chroma += (max(r, max(g, b)) - min(r, min(g, b))) / 255f
            }
            if (count == 0) return false
            return chroma / count < 0.15f
        }
    }
}
