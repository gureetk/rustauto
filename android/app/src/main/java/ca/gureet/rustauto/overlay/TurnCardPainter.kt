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
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Paints the turn cards ([NavDisplay]) into a transparent, surface-sized
 * [CanvasLayer] above the car app's map, at the places [OverlayLayout] gives.
 * Painted only when the display or layout changes (about once a second while
 * navigating, as the app updates its distances).
 *
 * [show] is called on the main thread; painting happens on the compositor's
 * GL thread.
 */
class TurnCardPainter : CanvasLayer.Painter {
    private class Frame(val display: NavDisplay?, val layout: OverlayLayout?)

    private val frame = AtomicReference(Frame(null, null))
    private val painted = AtomicReference<Frame?>(null)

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

    /** Shows [display] laid out by [layout]; null hides the cards. Any thread. */
    fun show(display: NavDisplay?, layout: OverlayLayout?) {
        frame.set(Frame(display, layout))
    }

    override fun needsPaint(): Boolean = painted.get() !== frame.get()

    override fun paint(canvas: Canvas) {
        val current = frame.get()
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val display = current.display
        val layout = current.layout
        if (display != null && layout != null) {
            try {
                paintCards(canvas, display, layout)
            } catch (e: RuntimeException) {
                // A bad image or text from the app must not stop the video.
                Log.w(TAG, "turn card paint failed", e)
            }
        }
        painted.set(current)
    }

    private fun paintCards(canvas: Canvas, display: NavDisplay, layout: OverlayLayout) {
        val cardColor = display.cardColor?.let { opaque(it) } ?: CARD
        val onCard = if (isLight(cardColor)) DARK_TEXT else Color.WHITE
        val onCardSecondary = if (isLight(cardColor)) DARK_TEXT_SECONDARY else TEXT_SECONDARY

        val card = layout.turnCard
        val guidance = display.guidance
        if (card != null && guidance != null) {
            val bottom = layout.lanes ?: layout.nextStrip ?: card
            val stack = RectF(card.left.toFloat(), card.top.toFloat(), card.right.toFloat(), bottom.bottom.toFloat())
            drawCardBackground(canvas, stack, cardColor, layout)

            // The strips under the card are a darker shade of it, inside the same rounded shape.
            val strips = listOfNotNull(layout.nextStrip, layout.lanes)
            if (strips.isNotEmpty()) {
                val corner = layout.px(OverlayLayout.CORNER_DP)
                path.reset()
                path.addRoundRect(stack, corner, corner, Path.Direction.CW)
                canvas.save()
                canvas.clipPath(path)
                fill.clearShadowLayer()
                fill.color = shade(cardColor, STRIP_SHADE)
                for (strip in strips) canvas.drawRect(rectOf(strip), fill)
                canvas.restore()
            }

            when (guidance) {
                is Guidance.Routing -> {
                    drawRouting(canvas, guidance, card, layout, onCard, onCardSecondary)
                    layout.nextStrip?.let { strip -> guidance.next?.let { drawNext(canvas, it, strip, layout, onCard, onCardSecondary) } }
                    layout.lanes?.let { strip -> guidance.lanes?.let { drawLanes(canvas, it, strip, layout) } }
                }
                is Guidance.Message -> drawMessage(canvas, guidance, card, layout, onCard, onCardSecondary)
            }
        }

        val etaRect = layout.eta
        val eta = display.eta
        if (etaRect != null && eta != null) drawEta(canvas, eta, etaRect, layout)
    }

    private fun drawCardBackground(canvas: Canvas, area: RectF, color: Int, layout: OverlayLayout) {
        val corner = layout.px(OverlayLayout.CORNER_DP)
        fill.color = color
        fill.setShadowLayer(layout.px(4f), 0f, layout.px(1f), SHADOW)
        canvas.drawRoundRect(area, corner, corner, fill)
        fill.clearShadowLayer()
    }

    private fun drawRouting(
        canvas: Canvas,
        routing: Guidance.Routing,
        card: PixelRect,
        layout: OverlayLayout,
        color: Int,
        secondary: Int,
    ) {
        val pad = layout.px(OverlayLayout.PADDING_DP)
        val step = routing.current
        if (routing.loading || step == null) {
            text.typeface = Typeface.DEFAULT_BOLD
            text.textSize = layout.px(OverlayLayout.ROAD_TEXT_DP)
            text.color = secondary
            val label = if (routing.loading) "Loading route…" else "Follow the route"
            val textLayout = fitText(listOf(label), (card.width - 2 * pad).roundToInt(), 2) ?: return
            drawLayout(canvas, textLayout, card.left + pad, card.top + (card.height - textLayout.height) / 2f)
            return
        }

        val icon = layout.px(OverlayLayout.ICON_DP)
        rect.set(card.left + pad, card.top + (card.height - icon) / 2f, card.left + pad + icon, card.top + (card.height + icon) / 2f)
        drawManeuver(canvas, step, rect, color)

        val textLeft = rect.right + pad
        val textWidth = (card.right - pad - textLeft).roundToInt()
        if (textWidth <= 0) return
        val distanceLine = if (step.distance != null) layout.px(OverlayLayout.DISTANCE_LINE_DP) else 0f
        val slot = card.height - 2 * pad
        val roadLines = if (step.distance != null) OverlayLayout.ROAD_LINES else OverlayLayout.ROAD_LINES + 1

        // Under a distance the road is secondary; alone it's the main line.
        text.typeface = Typeface.DEFAULT
        text.textSize = layout.px(OverlayLayout.ROAD_TEXT_DP)
        text.color = if (step.distance != null) secondary else color
        val road = fitText(step.text, textWidth, roadLines)
        val block = distanceLine + (road?.height ?: 0)
        var y = card.top + pad + max(0f, (slot - block) / 2f)

        step.distance?.let { distance ->
            text.typeface = Typeface.DEFAULT_BOLD
            text.textSize = layout.px(OverlayLayout.DISTANCE_TEXT_DP)
            text.color = color
            val line = TextUtils.ellipsize(distance, text, textWidth.toFloat(), TextUtils.TruncateAt.END).toString()
            val metrics = text.fontMetrics
            val baseline = y + (distanceLine - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
            canvas.drawText(line, textLeft, baseline, text)
            y += distanceLine
        }
        if (road != null) drawLayout(canvas, road, textLeft, y)
    }

    private fun drawNext(
        canvas: Canvas,
        step: StepCard,
        strip: PixelRect,
        layout: OverlayLayout,
        color: Int,
        secondary: Int,
    ) {
        val pad = layout.px(OverlayLayout.PADDING_DP)
        val centerY = strip.top + strip.height / 2f
        text.typeface = Typeface.DEFAULT
        text.textSize = layout.px(OverlayLayout.NEXT_TEXT_DP)
        text.color = secondary
        val label = "Then"
        val baseline = centerY - (text.fontMetrics.ascent + text.fontMetrics.descent) / 2f
        canvas.drawText(label, strip.left + pad, baseline, text)

        val icon = layout.px(OverlayLayout.NEXT_ICON_DP)
        val iconLeft = strip.left + pad + text.measureText(label) + layout.px(8f)
        rect.set(iconLeft, centerY - icon / 2f, iconLeft + icon, centerY + icon / 2f)
        drawManeuver(canvas, step, rect, color)

        val textLeft = rect.right + layout.px(8f)
        val width = strip.right - pad - textLeft
        val value = step.text.lastOrNull() ?: return
        if (width <= 0f) return
        text.color = color
        val line = TextUtils.ellipsize(value, text, width, TextUtils.TruncateAt.END).toString()
        canvas.drawText(line, textLeft, baseline, text)
    }

    private fun drawLanes(canvas: Canvas, image: AppImage, strip: PixelRect, layout: OverlayLayout) {
        val pad = layout.px(OverlayLayout.PADDING_DP)
        val height = layout.px(OverlayLayout.LANES_IMAGE_DP)
        val centerY = strip.top + strip.height / 2f
        rect.set(strip.left + pad, centerY - height / 2f, strip.right - pad, centerY + height / 2f)
        drawImage(canvas, image, rect, Color.WHITE)
    }

    private fun drawMessage(
        canvas: Canvas,
        message: Guidance.Message,
        card: PixelRect,
        layout: OverlayLayout,
        color: Int,
        secondary: Int,
    ) {
        val pad = layout.px(OverlayLayout.PADDING_DP)
        var textLeft = card.left + pad
        val image = message.image
        if (image != null) {
            val icon = layout.px(OverlayLayout.ICON_DP)
            rect.set(textLeft, card.top + (card.height - icon) / 2f, textLeft + icon, card.top + (card.height + icon) / 2f)
            if (drawImage(canvas, image, rect, color)) textLeft = rect.right + pad
        }
        val width = (card.right - pad - textLeft).roundToInt()
        if (width <= 0) return

        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = layout.px(MESSAGE_TITLE_DP)
        text.color = color
        val title = fitText(message.title, width, 2)
        text.typeface = Typeface.DEFAULT
        text.textSize = layout.px(OverlayLayout.NEXT_TEXT_DP)
        text.color = secondary
        val body = fitText(message.text, width, if (title == null) 3 else 2)

        val block = (title?.height ?: 0) + (body?.height ?: 0)
        var y = card.top + max(pad, (card.height - block) / 2f)
        if (title != null) {
            drawLayout(canvas, title, textLeft, y)
            y += title.height
        }
        if (body != null) drawLayout(canvas, body, textLeft, y)
    }

    private fun drawEta(canvas: Canvas, eta: Eta, area: PixelRect, layout: OverlayLayout) {
        drawCardBackground(canvas, rectOf(area), CARD, layout)
        val pad = layout.px(OverlayLayout.PADDING_DP)
        val width = area.width - 2 * pad
        if (width <= 0f) return

        // Line 1: time left (in the app's traffic colour). Line 2: distance and arrival.
        val primary = eta.remainingTime ?: eta.arrival ?: eta.remainingDistance ?: return
        val rest = when (primary) {
            eta.remainingTime -> listOfNotNull(eta.remainingDistance, eta.arrival)
            eta.arrival -> listOfNotNull(eta.remainingDistance)
            else -> emptyList()
        }

        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = layout.px(OverlayLayout.ETA_TIME_TEXT_DP)
        text.color = if (primary == eta.remainingTime) eta.timeColor?.let { readable(it) } ?: Color.WHITE else Color.WHITE
        val big = text.fontMetrics
        val bigHeight = big.descent - big.ascent
        text.textSize = layout.px(OverlayLayout.ETA_DETAIL_TEXT_DP)
        val small = text.fontMetrics
        val smallHeight = if (rest.isEmpty()) 0f else small.descent - small.ascent
        val top = area.top + (area.height - bigHeight - smallHeight) / 2f

        text.textSize = layout.px(OverlayLayout.ETA_TIME_TEXT_DP)
        canvas.drawText(ellipsize(primary, width), area.left + pad, top - big.ascent, text)
        if (rest.isEmpty()) return

        text.typeface = Typeface.DEFAULT
        text.textSize = layout.px(OverlayLayout.ETA_DETAIL_TEXT_DP)
        val baseline = top + bigHeight - small.ascent
        var x = area.left + pad
        val right = area.right - pad
        rest.forEachIndexed { index, part ->
            if (x >= right) return
            val value = if (index == 0) part else " · $part"
            text.color = if (part == eta.remainingDistance) eta.distanceColor?.let { readable(it) } ?: TEXT_SECONDARY else TEXT_SECONDARY
            val shown = ellipsize(value, right - x)
            canvas.drawText(shown, x, baseline, text)
            x += text.measureText(shown)
        }
    }

    private fun drawManeuver(canvas: Canvas, step: StepCard, area: RectF, color: Int) {
        val image = step.image
        if (image != null && drawImage(canvas, image, area, color)) return
        drawGlyph(canvas, step.glyph, area, color)
    }

    /**
     * Draws [image] fitted and centred in [area]. With the app's tint, the
     * image is drawn in that colour. Without one, a mostly dark, colourless
     * image (a black arrow meant to be tinted) is drawn in [fallbackTint] so
     * it shows on the dark card; anything else is drawn as it is.
     * Returns false if the image couldn't be drawn.
     */
    private fun drawImage(canvas: Canvas, image: AppImage, area: RectF, fallbackTint: Int?): Boolean {
        val drawable = image.drawable
        val iw = drawable.intrinsicWidth
        val ih = drawable.intrinsicHeight
        val scale = if (iw > 0 && ih > 0) min(area.width() / iw, area.height() / ih) else 1f
        val w = (if (iw > 0) iw * scale else area.width()).roundToInt()
        val h = (if (ih > 0) ih * scale else area.height()).roundToInt()
        if (w <= 0 || h <= 0 || w > MAX_IMAGE_PX || h > MAX_IMAGE_PX) return false
        val bitmap = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                drawable.setBounds(0, 0, w, h)
                drawable.draw(Canvas(bmp))
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "couldn't draw the app's image", e)
            return false
        }
        val tint = image.tint?.let { readable(it) }
            ?: fallbackTint?.takeIf { isDarkAndColourless(bitmap) }
        imagePaint.colorFilter = tint?.let { PorterDuffColorFilter(it, PorterDuff.Mode.SRC_IN) }
        canvas.drawBitmap(bitmap, area.centerX() - w / 2f, area.centerY() - h / 2f, imagePaint)
        bitmap.recycle()
        return true
    }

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
        const val TAG = "rustauto"

        const val MESSAGE_TITLE_DP = 22f
        const val STRIP_SHADE = 0.72f
        const val MAX_IMAGE_PX = 2048

        val CARD = Color.rgb(32, 33, 36)
        val SHADOW = Color.argb(110, 0, 0, 0)
        val TEXT_SECONDARY = Color.rgb(189, 193, 198)
        val DARK_TEXT = Color.rgb(32, 33, 36)
        val DARK_TEXT_SECONDARY = Color.rgb(60, 64, 67)

        fun opaque(color: Int): Int = color or (0xFF shl 24)

        fun luminance(color: Int): Float =
            (0.2126f * Color.red(color) + 0.7152f * Color.green(color) + 0.0722f * Color.blue(color)) / 255f

        fun isLight(color: Int): Boolean = luminance(color) > 0.6f

        fun shade(color: Int, factor: Float): Int = Color.rgb(
            (Color.red(color) * factor).roundToInt(),
            (Color.green(color) * factor).roundToInt(),
            (Color.blue(color) * factor).roundToInt(),
        )

        /** [color], made opaque and lightened if it would vanish on the dark cards. */
        fun readable(color: Int): Int {
            val solid = opaque(color)
            return if (luminance(solid) < 0.25f) Color.WHITE else solid
        }

        /** True for an image whose visible pixels are dark and grey, like an untinted black icon. */
        fun isDarkAndColourless(bitmap: Bitmap): Boolean {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            var count = 0
            var lum = 0f
            var chroma = 0f
            for (p in pixels) {
                if (Color.alpha(p) < 128) continue
                count++
                lum += luminance(p)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                chroma += (max(r, max(g, b)) - min(r, min(g, b))) / 255f
            }
            if (count == 0) return false
            return lum / count < 0.35f && chroma / count < 0.15f
        }
    }
}
