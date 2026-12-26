package ca.gureet.rustauto.projection

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
import ca.gureet.rustauto.theme.toRectF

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
 * on the driver display ("↰ 200 m · 9 min · 3.9 km · 07:43").
 */
class TripPillPainter(typeface: Typeface) : CanvasLayer.Painter {
    private data class Content(val trip: TripPill, val layout: DriverMapLayout)

    @Volatile
    private var content: Content? = null

    @Volatile
    private var stale = true

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = BACKGROUND }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { this.typeface = typeface }
    private val maneuvers = ManeuverPainter()
    private val icon = RectF()
    private val digit = Rect()

    /** Shows [trip] where [layout] puts it, or nothing if either is null. Any thread. */
    fun show(trip: TripPill?, layout: DriverMapLayout?) {
        val next = if (trip == null || layout == null) null else Content(trip, layout)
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
        val (trip, layout) = content ?: return
        val parts = parts(trip)
        val visible = trip.turn?.let(maneuvers::visible)
        // The side of the whole icon, edges included, for the arrow in it to be the right height.
        val iconSide = if (visible == null) 0f else layout.pillHeight * ICON_HEIGHT / visible.height()
        val iconRoom = if (visible == null) 0f else iconSide * visible.width() + layout.pillHeight * ICON_GAP
        text.textSize = layout.pillHeight * TEXT_SIZE
        val whole = text.measureText(parts.joinToString("") { it.first })
        val pill = layout.pill((iconRoom + whole).toInt() + 1)
        canvas.drawRoundRect(pill.toRectF(), pill.height / 2f, pill.height / 2f, fill)
        var x = pill.left + layout.pillPadding.toFloat()
        val middle = pill.top + pill.height / 2f
        if (trip.turn != null && visible != null) {
            val left = x - iconSide * visible.left
            val top = middle - iconSide * visible.centerY()
            icon.set(left, top, left + iconSide, top + iconSide)
            maneuvers.draw(canvas, trip.turn, icon, WHITE, BACKGROUND)
            x += iconRoom
        }
        // Text too long for the pill is squeezed to fit.
        val room = pill.width - 2 * layout.pillPadding - iconRoom
        if (whole > room) text.textSize *= room / whole
        text.getTextBounds("0", 0, 1, digit)
        val baseline = middle - digit.exactCenterY()
        for ((part, color) in parts) {
            text.color = color
            canvas.drawText(part, x, baseline, text)
            x += text.measureText(part)
        }
    }

    companion object {
        private const val TEXT_SIZE = 0.52f

        /** The turn's arrow, without the icon's empty edges, and the space after it. */
        private const val ICON_HEIGHT = 0.46f
        private const val ICON_GAP = 0.22f
        private const val BACKGROUND = 0xE61B1D22.toInt()
        private const val MIN_LUMA = 90
        private const val SEPARATOR = " \u00b7 "

        /** The pill's pieces of text with their colours: the time in the traffic's, the rest white. */
        internal fun parts(trip: TripPill): List<Pair<String, Int>> = listOfNotNull(
            trip.turn?.distance?.let { it to WHITE },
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
