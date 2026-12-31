package ca.gureet.rustauto.projection

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.overlay.Eta
import ca.gureet.rustauto.overlay.Guidance
import ca.gureet.rustauto.overlay.ManeuverPainter
import ca.gureet.rustauto.overlay.NavDisplay
import ca.gureet.rustauto.overlay.StepCard
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.toRectF
import kotlin.math.min
import kotlin.math.roundToInt

/** What the pill on the driver display shows of a trip. */
data class TripPill(val turn: StepCard?, val eta: Eta?) {
    companion object {
        /** Null when the map app has no turn and no arrival to show. */
        fun of(navigation: NavDisplay?): TripPill? {
            val turn = (navigation?.guidance as? Guidance.Routing)?.takeUnless { it.loading }?.current
            val eta = navigation?.eta
            return if (turn == null && eta == null) null else TripPill(turn, eta)
        }
    }
}

/**
 * The next turn, time left, distance left and arrival time in one small pill
 * on the driver display ("↰ 200 m | 9 min · 3.9 km · 07:43"). The turn's end
 * is in the main screen's turn card colour, so the two read as one design.
 */
class TripPillPainter(typeface: Typeface) : CanvasLayer.Painter {
    private data class Content(val trip: TripPill, val layout: DriverMapLayout, val night: Boolean)

    @Volatile
    private var content: Content? = null

    @Volatile
    private var stale = true

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outline = Path()
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { this.typeface = typeface }
    private val maneuvers = ManeuverPainter()
    private val icon = RectF()
    private val digit = Rect()

    /** Shows [trip] where [layout] puts it, in the colours for [night] or day, or nothing if either is null. Any thread. */
    fun show(trip: TripPill?, layout: DriverMapLayout?, night: Boolean = true) {
        val next = if (trip == null || layout == null) null else Content(trip, layout, night)
        if (next == content) return
        content = next
        stale = true
    }

    /** Paint again, for a new size. Any thread. */
    fun repaint() {
        stale = true
    }

    override fun needsPaint(): Boolean = stale

    override fun paint(canvas: Canvas) {
        stale = false
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val (trip, layout, night) = content ?: return
        val turn = trip.turn
        val distance = turn?.distance?.takeIf { it.isNotBlank() }.orEmpty()
        val parts = parts(trip)
        val visible = turn?.let(maneuvers::visible)
        // The side of the whole icon, edges included, for the arrow in it to be the right height.
        val iconSide = if (visible == null) 0f else layout.pillHeight * ICON_HEIGHT / visible.height()
        val iconWidth = if (visible == null) 0f else iconSide * visible.width()
        val iconGap = if (visible == null || distance.isEmpty()) 0f else layout.pillHeight * ICON_GAP
        val hasTurn = visible != null || distance.isNotEmpty()
        // Either side of where the turn's colour ends.
        val seam = if (hasTurn && parts.isNotEmpty()) layout.pillHeight * SEAM else 0f
        text.textSize = layout.pillHeight * TEXT_SIZE
        val fixed = iconWidth + iconGap + 2 * seam
        val whole = text.measureText(distance) + text.measureText(parts.joinToString("") { it.first })
        val pill = layout.pill((fixed + whole).toInt() + 1)
        // Text too long for the pill is squeezed to fit.
        val room = pill.width - 2 * layout.pillPadding - fixed
        if (whole > room) text.textSize *= room.coerceAtLeast(1f) / whole

        val start = pill.left + layout.pillPadding.toFloat()
        val turnEnd = if (seam > 0f) (start + iconWidth + iconGap + text.measureText(distance) + seam).roundToInt().toFloat() else pill.right.toFloat()
        val turnColor = CarTheme.of(night).turnCard
        drawBackground(canvas, pill.toRectF(), if (hasTurn) turnEnd else pill.left.toFloat(), turnColor)

        var x = start
        val middle = pill.top + pill.height / 2f
        if (turn != null && visible != null) {
            val left = x - iconSide * visible.left
            val top = middle - iconSide * visible.centerY()
            icon.set(left, top, left + iconSide, top + iconSide)
            maneuvers.draw(canvas, turn, icon, WHITE, turnColor)
            x += iconWidth + iconGap
        }
        text.getTextBounds("0", 0, 1, digit)
        val baseline = middle - digit.exactCenterY()
        if (distance.isNotEmpty()) {
            text.color = WHITE
            canvas.drawText(distance, x, baseline, text)
        }
        if (hasTurn) x = turnEnd + seam
        for ((part, color) in parts) {
            text.color = color
            canvas.drawText(part, x, baseline, text)
            x += text.measureText(part)
        }
    }

    /** The pill: in [turnColor] up to [turnEnd], dark after it. */
    private fun drawBackground(canvas: Canvas, pill: RectF, turnEnd: Float, turnColor: Int) {
        val round = pill.height() / 2f
        val split = min(turnEnd, pill.right)
        if (split < pill.right) half(canvas, pill, split, pill.right, if (split > pill.left) 0f else round, round, BACKGROUND)
        if (split > pill.left) half(canvas, pill, pill.left, split, round, if (split < pill.right) 0f else round, turnColor)
    }

    private fun half(canvas: Canvas, pill: RectF, left: Float, right: Float, leftCorner: Float, rightCorner: Float, color: Int) {
        outline.rewind()
        outline.addRoundRect(
            RectF(left, pill.top, right, pill.bottom),
            floatArrayOf(leftCorner, leftCorner, rightCorner, rightCorner, rightCorner, rightCorner, leftCorner, leftCorner),
            Path.Direction.CW,
        )
        fill.color = color
        canvas.drawPath(outline, fill)
    }

    companion object {
        private const val TEXT_SIZE = 0.52f

        /** The turn's arrow, without the icon's empty edges, and the space after it. */
        private const val ICON_HEIGHT = 0.46f
        private const val ICON_GAP = 0.22f
        private const val SEAM = 0.36f
        private const val BACKGROUND = 0xF2101214.toInt()
        private const val MIN_LUMA = 90
        private const val SEPARATOR = " \u00b7 "

        /** The text after the turn, in pieces with their colours: the time in the traffic's, the rest white. */
        internal fun parts(trip: TripPill): List<Pair<String, Int>> = listOfNotNull(
            trip.eta?.run { remainingTime?.let { it to (timeColor?.let(::readable) ?: WHITE) } },
            trip.eta?.remainingDistance?.let { it to WHITE },
            trip.eta?.arrival?.let { it to WHITE },
        ).filter { it.first.isNotBlank() }
            .flatMapIndexed { i, part -> if (i == 0) listOf(part) else listOf(SEPARATOR to WHITE, part) }

        /** The app's [color], or white if it's too dark for the pill: apps pick them for light cards too. */
        private fun readable(color: Int): Int {
            val luma = ((color shr 16 and 0xFF) * 30 + (color shr 8 and 0xFF) * 59 + (color and 0xFF) * 11) / 100
            return if (luma < MIN_LUMA) WHITE else color or OPAQUE
        }

        private const val WHITE = -1
        private const val OPAQUE = 0xFF shl 24
    }
}
