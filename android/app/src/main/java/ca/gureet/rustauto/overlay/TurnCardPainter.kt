package ca.gureet.rustauto.overlay

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Draws the navigation cards ([NavDisplay]) at the places [OverlayLayout]
 * gives, in the look of Vela's phone screen: the turn card in the theme's
 * turn card colour with the lanes on a darker strip along its foot, the
 * "Then" tab hanging off its lower left, and the trip card at the map's foot
 * like Vela's bottom bar. Part of the car screen's dashboard
 * ([ca.gureet.rustauto.dashboard.DashboardPainter]), which calls it on the
 * compositor's GL thread.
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
    private val path = Path()
    private val regular = Typeface.create(Typeface.DEFAULT, 400, false)
    private val medium = Typeface.create(Typeface.DEFAULT, 500, false)

    /** Draws [display] laid out by [layout] in [theme] over whatever [canvas] holds. */
    fun draw(canvas: Canvas, display: NavDisplay, layout: OverlayLayout, theme: CarTheme, opacity: Float = 1f) {
        try {
            display.guidance?.let { drawTurnCard(canvas, it, layout, theme, opacity) }
            display.eta?.let { drawTripCard(canvas, it, layout, theme, opacity) }
        } catch (e: RuntimeException) {
            // A bad image or text from the app must not stop the video.
            Log.w(TAG, "turn card paint failed", e)
        }
    }

    private fun drawTurnCard(canvas: Canvas, guidance: Guidance, layout: OverlayLayout, theme: CarTheme, opacity: Float) {
        val area = layout.turnCard ?: return
        val card = layout.card?.toRectF() ?: return
        val corner = layout.px(OverlayLayout.CORNER_DP)
        val tabCorner = layout.px(OverlayLayout.TAB_CORNER_DP)
        // The card and its tab keep at least CARD_MIN_OPACITY so they read in sunlight.
        val alpha = alpha(opacity.coerceAtLeast(CARD_MIN_OPACITY))
        val routing = guidance as? Guidance.Routing
        val next = routing?.next
        val tab = if (next == null) null else layout.nextStrip?.let { tabArea(next, it, layout) }

        // See-through cards have no shadow; the arrow and text always stay solid.
        if (opacity >= 1f) {
            cards.shadow(canvas, card, corner, theme, layout.px(1f))
            tab?.let { cards.shadow(canvas, it, tabCorner, theme, layout.px(1f)) }
        }
        // The card's corners are square where the tab hangs off it.
        val left = if (tab == null) corner else 0f
        val right = if (tab == null || tab.right < card.right - corner) corner else 0f
        fill.color = withAlpha(theme.turnCard, alpha)
        canvas.drawPath(rounded(card, corner, corner, right, left), fill)

        when (guidance) {
            is Guidance.Routing -> {
                drawRouting(canvas, guidance, area, layout, theme)
                val lanes = guidance.lanes
                if (lanes != null) layout.lanes?.let { drawLanes(canvas, lanes, it, right, left, layout, theme) }
                if (next != null && tab != null) {
                    fill.color = withAlpha(theme.turnCardThen, alpha)
                    canvas.drawPath(rounded(tab, 0f, 0f, tabCorner, tabCorner), fill)
                    drawNext(canvas, next, tab, layout, theme)
                }
            }
            is Guidance.Message -> drawMessage(canvas, guidance, area, layout, theme)
        }
    }

    /** End, then the time left over the distance and arrival, as on Vela's bottom bar. */
    private fun drawTripCard(canvas: Canvas, eta: Eta, layout: OverlayLayout, theme: CarTheme, opacity: Float) {
        val area = layout.eta ?: return
        val corner = layout.px(OverlayLayout.CORNER_DP)
        if (opacity >= 1f) {
            cards.draw(canvas, area.toRectF(), corner, theme, layout.px(1f))
        } else {
            fill.color = withAlpha(theme.surface, alpha(opacity))
            canvas.drawRoundRect(area.toRectF(), corner, corner, fill)
        }
        val inset = layout.px(16f)
        val end = layout.end
        val left = if (end == null) area.left + inset else end.right.toFloat()
        drawEta(canvas, eta, left, area.right - inset, area, layout, theme)
        end?.let { drawEnd(canvas, it, layout, theme) }
    }

    /** The app's End navigation button: an X in a thin ring, as Vela draws its own. */
    private fun drawEnd(canvas: Canvas, area: PixelRect, layout: OverlayLayout, theme: CarTheme) {
        val cx = area.left + area.width / 2f
        val cy = area.top + area.height / 2f
        stroke.color = withAlpha(theme.onSurface, 0x80)
        stroke.strokeWidth = layout.px(1.5f)
        canvas.drawCircle(cx, cy, (layout.px(OverlayLayout.END_RING_DP) - stroke.strokeWidth) / 2f, stroke)
        val half = layout.px(8f)
        stroke.color = theme.onSurface
        stroke.strokeWidth = layout.px(2.5f)
        canvas.drawLine(cx - half, cy - half, cx + half, cy + half, stroke)
        canvas.drawLine(cx - half, cy + half, cx + half, cy - half, stroke)
    }

    /** The maneuver icon, then the distance over the road in bigger type. */
    private fun drawRouting(canvas: Canvas, routing: Guidance.Routing, card: PixelRect, layout: OverlayLayout, theme: CarTheme) {
        val color = theme.onTurnCard
        val inset = layout.px(18f)
        val step = routing.current
        text.color = color
        if (routing.loading || step == null) {
            text.typeface = medium
            text.textSize = layout.px(OverlayLayout.ROAD_WRAPPED_TEXT_DP)
            val label = if (routing.loading) "Loading route…" else "Follow the route"
            val textLayout = fitText(listOf(label), (card.width - 2 * inset).roundToInt(), 2) ?: return
            drawLayout(canvas, textLayout, card.left + inset, card.top + (card.height - textLayout.height) / 2f)
            return
        }

        iconArea(card, layout)
        maneuvers.draw(canvas, step, rect, color, theme.turnCard)

        val textLeft = rect.right + layout.px(OverlayLayout.ICON_GAP_DP)
        val textWidth = (card.right - inset - textLeft).roundToInt()
        if (textWidth <= 0) return
        val distanceLine = if (step.distance != null) layout.px(OverlayLayout.DISTANCE_LINE_DP) else 0f
        val road = roadLayout(step, textWidth, layout)
        var y = card.top + max(0f, (card.height - distanceLine - (road?.height ?: 0)) / 2f)
        step.distance?.let { distance ->
            text.typeface = regular
            text.textSize = layout.px(OverlayLayout.DISTANCE_TEXT_DP)
            canvas.drawTextLine(text, distance, textLeft, textLeft + textWidth, y, distanceLine)
            y += distanceLine
        }
        if (road != null) drawLayout(canvas, road, textLeft, y)
    }

    /** Where the step goes: on one line in big type if it can be, or else smaller and wrapped. */
    private fun roadLayout(step: StepCard, width: Int, layout: OverlayLayout): StaticLayout? {
        text.typeface = medium
        text.textSize = layout.px(OverlayLayout.ROAD_TEXT_DP)
        StepText.standalone(step.text).firstOrNull { text.measureText(it) <= width }?.let { return fitText(listOf(it), width, 1) }
        text.textSize = layout.px(OverlayLayout.ROAD_WRAPPED_TEXT_DP)
        // Two lines under a distance; three on their own.
        return fitText(step.text, width, if (step.distance != null) 2 else 3)
    }

    /** Sets [rect] to where the arrow goes on the turn card. */
    private fun iconArea(card: PixelRect, layout: OverlayLayout) {
        val icon = layout.px(OverlayLayout.ICON_DP)
        val left = card.left + layout.px(OverlayLayout.ICON_GAP_DP)
        val top = card.top + (card.height - icon) / 2f
        rect.set(left, top, left + icon, top + icon)
    }

    /** The "Then" tab in [strip]: as wide as its text needs. */
    private fun tabArea(step: StepCard, strip: PixelRect, layout: OverlayLayout): RectF {
        nextText(layout)
        val road = step.text.lastOrNull()?.let { layout.px(TAB_GAP_DP) + text.measureText(it) } ?: 0f
        val wanted = 2 * layout.px(TAB_INSET_DP) + text.measureText(THEN) + layout.px(TAB_GAP_DP) + layout.px(OverlayLayout.NEXT_ICON_DP) + road
        val area = strip.toRectF()
        // Rounded up, so the text that set the width isn't cut short by it.
        area.right = min(area.right, area.left + wanted.roundToInt() + 1f)
        return area
    }

    private fun nextText(layout: OverlayLayout) {
        text.typeface = medium
        text.textSize = layout.px(OverlayLayout.NEXT_TEXT_DP)
    }

    /** "Then", the next maneuver's icon and its road, on the tab. */
    private fun drawNext(canvas: Canvas, step: StepCard, tab: RectF, layout: OverlayLayout, theme: CarTheme) {
        nextText(layout)
        text.color = theme.onTurnCard
        val left = tab.left + layout.px(TAB_INSET_DP)
        canvas.drawTextLine(text, THEN, left, tab.right, tab.top, tab.height())
        val icon = layout.px(OverlayLayout.NEXT_ICON_DP)
        val iconLeft = left + text.measureText(THEN) + layout.px(TAB_GAP_DP)
        rect.set(iconLeft, tab.centerY() - icon / 2f, iconLeft + icon, tab.centerY() + icon / 2f)
        maneuvers.draw(canvas, step, rect, theme.onTurnCard, theme.turnCardThen)
        val road = step.text.lastOrNull() ?: return
        canvas.drawTextLine(text, road, rect.right + layout.px(TAB_GAP_DP), tab.right - layout.px(TAB_INSET_DP), tab.top, tab.height())
    }

    /** The app's lane image on a darker strip along the card's foot, whose bottom corners are [right] and [left]. */
    private fun drawLanes(canvas: Canvas, image: AppImage, strip: PixelRect, right: Float, left: Float, layout: OverlayLayout, theme: CarTheme) {
        fill.color = CarTheme.LANES_SHADE
        canvas.drawPath(rounded(strip.toRectF(), 0f, 0f, right, left), fill)
        val pad = layout.px(12f)
        val height = layout.px(OverlayLayout.LANES_IMAGE_DP)
        val centerY = strip.top + strip.height / 2f
        rect.set(strip.left + pad, centerY - height / 2f, strip.right - pad, centerY + height / 2f)
        maneuvers.drawImage(canvas, image, rect, theme.onTurnCard, theme.turnCard)
    }

    private fun drawMessage(canvas: Canvas, message: Guidance.Message, card: PixelRect, layout: OverlayLayout, theme: CarTheme) {
        val color = theme.onTurnCard
        val inset = layout.px(18f)
        var textLeft = card.left + inset
        val image = message.image
        if (image != null) {
            iconArea(card, layout)
            if (maneuvers.drawImage(canvas, image, rect, color, theme.turnCard)) textLeft = rect.right + layout.px(OverlayLayout.ICON_GAP_DP)
        }
        val width = (card.right - inset - textLeft).roundToInt()
        if (width <= 0) return

        text.typeface = medium
        text.color = color
        text.textSize = layout.px(OverlayLayout.ROAD_WRAPPED_TEXT_DP)
        val title = fitText(message.title, width, 2)
        text.typeface = regular
        text.textSize = layout.px(OverlayLayout.ETA_DETAIL_TEXT_DP)
        text.color = withAlpha(color, 0xD9)
        val body = fitText(message.text, width, if (title == null) 3 else 2)

        val block = (title?.height ?: 0) + (body?.height ?: 0)
        var y = card.top + max(layout.px(8f), (card.height - block) / 2f)
        if (title != null) {
            drawLayout(canvas, title, textLeft, y)
            y += title.height
        }
        if (body != null) drawLayout(canvas, body, textLeft, y)
    }

    /**
     * Time left in big type, then distance and arrival under it, centred
     * between [left] and [right]. The time is in the app's traffic colour
     * when it gives one. Text too long for the card shrinks a little before
     * it's cut, so the arrival time stays readable.
     */
    private fun drawEta(canvas: Canvas, eta: Eta, left: Float, right: Float, area: PixelRect, layout: OverlayLayout, theme: CarTheme) {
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

        text.typeface = medium
        text.textSize = layout.px(OverlayLayout.ETA_TIME_TEXT_DP)
        text.color = (if (primary == eta.remainingTime) eta.timeColor else null)?.let { trafficColor(it, theme) } ?: theme.onSurface
        drawShrunk(canvas, primary, left, right, top, timeLine)
        if (rest.isEmpty()) return

        text.typeface = regular
        text.textSize = layout.px(OverlayLayout.ETA_DETAIL_TEXT_DP)
        text.color = theme.onSurfaceVariant
        drawShrunk(canvas, rest.joinToString(" · "), left, right, top + timeLine, detailLine)
    }

    /** One centred line of [value], down to [MIN_SHRINK] of its size to fit. */
    private fun drawShrunk(canvas: Canvas, value: String, left: Float, right: Float, top: Float, height: Float) {
        val width = text.measureText(value)
        if (width > right - left) text.textSize *= max(MIN_SHRINK, (right - left) / width)
        canvas.drawTextLine(text, value, left, right, top, height, center = true)
    }

    /** Apps' traffic colours are pale, for dark cards. By day the same hue goes deep, as Vela's does. */
    private fun trafficColor(color: Int, theme: CarTheme): Int {
        if (theme.night) return ManeuverPainter.onBackground(color, theme.surface, theme.onSurface)
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        if (hsv[1] < 0.15f) return theme.onSurface
        hsv[1] = max(hsv[1], 0.8f)
        hsv[2] = min(hsv[2], 0.55f)
        return Color.HSVToColor(hsv)
    }

    /** [area] with its own radius at each corner, clockwise from the top left. */
    private fun rounded(area: RectF, topLeft: Float, topRight: Float, bottomRight: Float, bottomLeft: Float): Path {
        path.rewind()
        path.addRoundRect(
            area,
            floatArrayOf(topLeft, topLeft, topRight, topRight, bottomRight, bottomRight, bottomLeft, bottomLeft),
            Path.Direction.CW,
        )
        return path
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
        const val TAG = "rustauto"
        const val THEN = "Then"
        const val TAB_INSET_DP = 18f
        const val TAB_GAP_DP = 8f

        /** The turn card stays at least this opaque however see-through the setting is. */
        const val CARD_MIN_OPACITY = 0.8f
        const val MIN_SHRINK = 0.75f

        fun alpha(opacity: Float): Int = (opacity.coerceIn(0f, 1f) * 255f).roundToInt()

        fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)
    }
}
