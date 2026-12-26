package ca.gureet.rustauto.overlay

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.WidgetCards
import ca.gureet.rustauto.theme.drawTextLine
import ca.gureet.rustauto.theme.toRectF
import kotlin.math.max
import kotlin.math.roundToInt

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
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val maneuvers = ManeuverPainter()
    private val rect = RectF()
    private val medium = Typeface.create(Typeface.DEFAULT, 500, false)
    private val semibold = Typeface.create(Typeface.DEFAULT, 600, false)
    private val bold = Typeface.create(Typeface.DEFAULT, 700, false)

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
            canvas.drawRoundRect(frame.toRectF(), c, c, fill)
        } else {
            cards.draw(canvas, frame.toRectF(), layout.px(OverlayLayout.CORNER_DP), theme, layout.px(1f))
        }
        val corner = layout.px(OverlayLayout.BLOCK_CORNER_DP)

        val guidance = display.guidance
        val card = layout.turnCard
        if (card != null && guidance != null) {
            fill.color = if (seeThrough) withAlpha(theme.turnCard, blockAlpha) else theme.turnCard
            canvas.drawRoundRect(card.toRectF(), corner, corner, fill)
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
            canvas.drawRoundRect(etaRect.toRectF(), corner, corner, fill)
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
        stroke.color = theme.error
        stroke.strokeWidth = layout.px(2.5f)
        canvas.drawLine(cx - half, cy - half, cx + half, cy + half, stroke)
        canvas.drawLine(cx - half, cy + half, cx + half, cy - half, stroke)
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
        maneuvers.draw(canvas, step, rect, color, theme.turnCard)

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
            canvas.drawTextLine(text, distance, textLeft, textLeft + textWidth, y, distanceLine)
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
        canvas.drawTextLine(text, label, left, strip.right.toFloat(), strip.top.toFloat(), strip.height.toFloat())

        val icon = layout.px(OverlayLayout.NEXT_ICON_DP)
        val iconLeft = left + text.measureText(label) + layout.px(10f)
        val centerY = strip.top + strip.height / 2f
        rect.set(iconLeft, centerY - icon / 2f, iconLeft + icon, centerY + icon / 2f)
        maneuvers.draw(canvas, step, rect, theme.onSurface, theme.surface)

        val value = step.text.lastOrNull() ?: return
        text.typeface = medium
        text.textSize = layout.px(OverlayLayout.NEXT_TEXT_DP)
        text.color = theme.onSurface
        canvas.drawTextLine(text, value, rect.right + layout.px(10f), strip.right - layout.px(10f), strip.top.toFloat(), strip.height.toFloat())
    }

    private fun drawLanes(canvas: Canvas, image: AppImage, strip: PixelRect, layout: OverlayLayout, theme: CarTheme) {
        val pad = layout.px(10f)
        val height = layout.px(OverlayLayout.LANES_IMAGE_DP)
        val centerY = strip.top + strip.height / 2f
        rect.set(strip.left + pad, centerY - height / 2f, strip.right - pad, centerY + height / 2f)
        maneuvers.drawImage(canvas, image, rect, theme.onSurface, theme.surface)
    }

    private fun drawMessage(canvas: Canvas, message: Guidance.Message, card: PixelRect, layout: OverlayLayout, theme: CarTheme) {
        val color = theme.onTurnCard
        val inset = layout.px(14f)
        var textLeft = card.left + inset
        val image = message.image
        if (image != null) {
            val icon = layout.px(OverlayLayout.ICON_DP)
            rect.set(textLeft, card.top + (card.height - icon) / 2f, textLeft + icon, card.top + (card.height + icon) / 2f)
            if (maneuvers.drawImage(canvas, image, rect, color, theme.turnCard)) textLeft = rect.right + layout.px(12f)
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
        text.color = (if (primary == eta.remainingTime) eta.timeColor else null)?.let { ManeuverPainter.onBackground(it, theme.surfaceTonal, theme.accent) }
            ?: theme.accent
        canvas.drawTextLine(text, primary, left, right, top, timeLine)
        if (rest.isEmpty()) return

        text.typeface = medium
        text.textSize = layout.px(OverlayLayout.ETA_DETAIL_TEXT_DP)
        text.color = theme.onSurfaceVariant
        canvas.drawTextLine(text, rest.joinToString(" · "), left, right, top + timeLine, detailLine)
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

    private companion object {
        /** The turn block stays at least this opaque however see-through the card is. */
        const val BLOCK_MIN_OPACITY = 0.8f

        fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)

        const val TAG = "rustauto"
    }
}
