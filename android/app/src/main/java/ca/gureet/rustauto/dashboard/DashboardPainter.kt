package ca.gureet.rustauto.dashboard

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import androidx.core.graphics.PathParser
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.media.NowPlaying
import ca.gureet.rustauto.media.PlaybackPosition
import ca.gureet.rustauto.overlay.NavDisplay
import ca.gureet.rustauto.overlay.TurnCardPainter
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

/** Everything the dashboard shows at one moment. */
data class DashboardFrame(
    val layout: DashboardLayout,
    val navigation: NavDisplay?,
    /** What's playing, or null for nothing. */
    val media: NowPlaying?,
    /** Where the track is, in whole seconds, so the player repaints once a second at most. */
    val positionMs: Long,
    /** False when rustauto can't read media sessions yet. */
    val mediaAccess: Boolean,
    val clock: String,
    /** The button under the driver's finger. */
    val pressed: Control?,
    /** The media app is full screen: only the rail is painted, with the music button lit. */
    val mediaOpen: Boolean = false,
    /** Conversations with unread messages, shown on the rail's messages button (Milestone 6). */
    val unread: Int = 0,
    /** The message panel is open: the messages button is lit. */
    val messagesOpen: Boolean = false,
)

/**
 * Paints the Milestone 4 dashboard over the car app's surface: the rail with
 * the clock and buttons, the music player (panel or mini player), and the
 * navigation card. Everything else stays transparent, so the map shows
 * through. While a media app is full screen (Milestone 7), only the rail.
 *
 * Painted on the compositor's GL thread, only when the frame changes: at
 * most once a second while music plays (the progress bar and clock), and
 * otherwise when something on it changes. The head unit only decodes the
 * video, so none of this costs it anything. Paint times are logged once a
 * minute or so to keep an eye on the phone's side.
 */
class DashboardPainter : CanvasLayer.Painter {
    private val frame = AtomicReference<DashboardFrame?>(null)
    private val painted = AtomicReference<DashboardFrame?>(null)

    private val turnCards = TurnCardPainter()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val iconStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val rect = RectF()
    private val medium = Typeface.create(Typeface.DEFAULT, 500, false)

    private var paints = 0
    private var paintNanos = 0L
    private var slowestNanos = 0L

    /** Sets what to paint next. Any thread. */
    fun show(next: DashboardFrame?) {
        frame.set(next)
    }

    override fun needsPaint(): Boolean = painted.get() != frame.get()

    override fun paint(canvas: Canvas) {
        val current = frame.get()
        val start = SystemClock.elapsedRealtimeNanos()
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (current != null) {
            try {
                paintFrame(canvas, current)
            } catch (e: RuntimeException) {
                // A bad bitmap or text from another app must not stop the video.
                Log.w(TAG, "dashboard paint failed", e)
            }
        }
        painted.set(current)
        recordPaint(SystemClock.elapsedRealtimeNanos() - start, canvas)
    }

    /** Logs the first paint, then a summary every [PAINTS_PER_LOG] paints. */
    private fun recordPaint(nanos: Long, canvas: Canvas) {
        paints++
        paintNanos += nanos
        slowestNanos = max(slowestNanos, nanos)
        if (paints == 1) {
            Log.i(TAG, "dashboard: first paint ${ms(nanos)} ms at ${canvas.width}x${canvas.height}")
        } else if (paints % PAINTS_PER_LOG == 0) {
            Log.i(
                TAG,
                "dashboard: $PAINTS_PER_LOG paints, average ${ms(paintNanos / PAINTS_PER_LOG)} ms, " +
                    "slowest ${ms(slowestNanos)} ms",
            )
            paintNanos = 0L
            slowestNanos = 0L
        }
    }

    private fun ms(nanos: Long): String = "%.1f".format(nanos / 1_000_000f)

    private fun paintFrame(canvas: Canvas, f: DashboardFrame) {
        val layout = f.layout
        if (f.mediaOpen) {
            drawRail(canvas, f)
            return
        }
        f.navigation?.let { turnCards.draw(canvas, it, layout.nav) }
        layout.playerColumn?.let { column ->
            fill.color = COLUMN
            canvas.drawRect(rectOf(column), fill)
        }
        layout.player?.let { slots ->
            if (slots.mini) {
                if (f.media != null) drawMini(canvas, f, slots, f.media)
            } else {
                drawPanel(canvas, f, slots)
            }
        }
        drawRail(canvas, f)
    }

    private fun drawRail(canvas: Canvas, f: DashboardFrame) {
        val layout = f.layout
        fill.clearShadowLayer()
        fill.color = RAIL
        canvas.drawRect(rectOf(layout.rail), fill)

        text.typeface = medium
        text.textSize = layout.px(20f)
        text.color = Color.WHITE
        drawCentred(canvas, f.clock, layout.clock)

        val corner = layout.px(16f)
        for (hit in layout.railButtons) {
            val area = rectOf(hit.rect)
            val active = when {
                f.messagesOpen -> hit.control == Control.MESSAGES
                f.mediaOpen -> hit.control == Control.MUSIC
                else -> hit.control == Control.MAPS && layout.mode == DashboardMode.FULL
            }
            if (active) {
                fill.color = RAIL_ACTIVE
                canvas.drawRoundRect(area, corner, corner, fill)
            }
            if (f.pressed == hit.control) {
                fill.color = PRESSED_LIGHT
                canvas.drawRoundRect(area, corner, corner, fill)
            }
            val icon = when (hit.control) {
                Control.MAPS -> Icon.MAPS
                Control.MUSIC -> Icon.MUSIC
                Control.MESSAGES -> Icon.MESSAGES
                // The music screen is full screen too, so the toggle leads back to split screen.
                Control.TOGGLE -> if (f.mediaOpen || layout.mode == DashboardMode.FULL) Icon.SPLIT else Icon.EXPAND
                Control.EXIT -> Icon.EXIT
                Control.PREVIOUS, Control.PLAY_PAUSE, Control.NEXT, Control.OPEN_PLAYER -> continue
            }
            val size = layout.px(if (icon == Icon.MAPS) 26f else 24f)
            drawIcon(canvas, icon, area.centerX(), area.centerY(), size, if (active) ICON_ACTIVE else ICON)
            if (hit.control == Control.MESSAGES && f.unread > 0) drawBadge(canvas, layout, area, f.unread)
        }
    }

    /** The number of unread conversations in a small blue pill on the messages button's corner. */
    private fun drawBadge(canvas: Canvas, layout: DashboardLayout, button: RectF, count: Int) {
        val label = if (count > 9) "9+" else count.toString()
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = layout.px(12f)
        val height = layout.px(20f)
        val width = max(height, text.measureText(label) + layout.px(12f))
        rect.set(button.right - layout.px(4f) - width, button.top + layout.px(4f), button.right - layout.px(4f), button.top + layout.px(4f) + height)
        fill.clearShadowLayer()
        fill.color = ICON_ACTIVE
        canvas.drawRoundRect(rect, height / 2f, height / 2f, fill)
        text.color = DARK_ICON
        drawLine(canvas, label, rect.left, rect.right, rect.top, height, center = true)
    }

    /**
     * The split-screen player, as a panel beside the map (text centred) or a
     * strip under it (text beside the art): app name, art, title and artist,
     * progress, previous, play/pause, next.
     */
    private fun drawPanel(canvas: Canvas, f: DashboardFrame, slots: PlayerSlots) {
        val layout = f.layout
        val media = f.media
        fun sp(dp: Float): Float = layout.px(dp) * slots.scale
        val corner = sp(12f)
        fill.clearShadowLayer()
        fill.color = PANEL
        canvas.drawRoundRect(rectOf(slots.frame), corner, corner, fill)
        if (f.pressed == Control.OPEN_PLAYER) {
            fill.color = PRESSED_LIGHT
            canvas.drawRoundRect(rectOf(slots.frame), corner, corner, fill)
        }

        slots.source?.let { source ->
            val iconSize = sp(16f)
            drawIcon(canvas, Icon.MUSIC, source.left + iconSize / 2f, source.top + source.height / 2f, iconSize, SECONDARY)
            text.typeface = Typeface.DEFAULT
            text.textSize = sp(14f)
            text.color = SECONDARY
            val label = media?.appLabel ?: "Music"
            val left = source.left + iconSize + sp(8f)
            drawLine(canvas, label, left, source.right.toFloat(), source.top.toFloat(), source.height.toFloat(), center = false)
        }

        slots.art?.let { drawArt(canvas, media?.art, it, sp(10f)) }

        val title: String
        val subtitle: String
        if (media != null) {
            title = media.title.ifEmpty { media.appLabel }
            subtitle = media.artist
        } else {
            title = "Nothing playing"
            subtitle = if (f.mediaAccess) "Play music on your phone" else "Allow notification access in rustauto's car screen settings"
        }
        val textArea = slots.text
        val centred = slots.style == PlayerStyle.PANEL
        val titleLine = sp(slots.titleDp + 6f)
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = sp(slots.titleDp)
        text.color = Color.WHITE
        drawLine(canvas, title, textArea.left.toFloat(), textArea.right.toFloat(), textArea.top.toFloat(), titleLine, centred)
        if (subtitle.isNotEmpty()) {
            text.typeface = Typeface.DEFAULT
            text.textSize = sp(slots.artistDp)
            text.color = SECONDARY
            drawLine(
                canvas,
                subtitle,
                textArea.left.toFloat(),
                textArea.right.toFloat(),
                textArea.top + titleLine,
                sp(slots.artistDp + 4f),
                centred,
            )
        }

        slots.progress?.let { progress ->
            drawProgress(canvas, ::sp, media, f.positionMs, progress, slots.progressTimes)
        }

        val enabled = media != null
        if (slots.showPrevious) {
            drawRoundButton(
                canvas,
                slots.previous,
                background = BUTTON,
                icon = Icon.PREVIOUS,
                iconSize = sp(slots.skipIconDp),
                iconColor = Color.WHITE,
                enabled = enabled,
                pressed = f.pressed == Control.PREVIOUS,
            )
        }
        drawRoundButton(
            canvas,
            slots.playPause,
            background = Color.WHITE,
            icon = if (media?.playing == true) Icon.PAUSE else Icon.PLAY,
            iconSize = sp(slots.playIconDp),
            iconColor = DARK_ICON,
            enabled = enabled,
            pressed = f.pressed == Control.PLAY_PAUSE,
        )
        drawRoundButton(
            canvas,
            slots.next,
            background = BUTTON,
            icon = Icon.NEXT,
            iconSize = sp(slots.skipIconDp),
            iconColor = Color.WHITE,
            enabled = enabled,
            pressed = f.pressed == Control.NEXT,
        )
    }

    /** The floating mini player: art, title and artist, previous, play/pause and next. */
    private fun drawMini(canvas: Canvas, f: DashboardFrame, slots: PlayerSlots, media: NowPlaying) {
        val layout = f.layout
        fun sp(dp: Float): Float = layout.px(dp) * slots.scale
        val corner = sp(16f)
        val frameRect = rectOf(slots.frame)
        fill.color = CARD
        fill.setShadowLayer(sp(4f), 0f, sp(1f), SHADOW)
        canvas.drawRoundRect(frameRect, corner, corner, fill)
        fill.clearShadowLayer()
        if (f.pressed == Control.OPEN_PLAYER) {
            fill.color = PRESSED_LIGHT
            canvas.drawRoundRect(frameRect, corner, corner, fill)
        }

        slots.art?.let { drawArt(canvas, media.art, it, sp(8f)) }

        val area = slots.text
        val titleLine = sp(20f)
        val artistLine = if (media.artist.isNotEmpty()) sp(18f) else 0f
        val top = area.top + (area.height - titleLine - artistLine) / 2f
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = sp(16f)
        text.color = Color.WHITE
        drawLine(canvas, media.title.ifEmpty { media.appLabel }, area.left.toFloat(), area.right.toFloat(), top, titleLine, center = false)
        if (artistLine > 0f) {
            text.typeface = Typeface.DEFAULT
            text.textSize = sp(14f)
            text.color = SECONDARY
            drawLine(canvas, media.artist, area.left.toFloat(), area.right.toFloat(), top + titleLine, artistLine, center = false)
        }

        if (slots.showPrevious) {
            drawRoundButton(
                canvas,
                slots.previous,
                background = BUTTON,
                icon = Icon.PREVIOUS,
                iconSize = sp(24f),
                iconColor = Color.WHITE,
                enabled = true,
                pressed = f.pressed == Control.PREVIOUS,
            )
        }
        drawRoundButton(
            canvas,
            slots.playPause,
            background = Color.WHITE,
            icon = if (media.playing) Icon.PAUSE else Icon.PLAY,
            iconSize = sp(26f),
            iconColor = DARK_ICON,
            enabled = true,
            pressed = f.pressed == Control.PLAY_PAUSE,
        )
        drawRoundButton(
            canvas,
            slots.next,
            background = BUTTON,
            icon = Icon.NEXT,
            iconSize = sp(24f),
            iconColor = Color.WHITE,
            enabled = true,
            pressed = f.pressed == Control.NEXT,
        )
    }

    /** A thin bar, with the elapsed time under its left end and the length under its right if [times]. */
    private fun drawProgress(
        canvas: Canvas,
        sp: (Float) -> Float,
        media: NowPlaying?,
        positionMs: Long,
        area: PixelRect,
        times: Boolean,
    ) {
        val barHeight = sp(4f)
        val radius = barHeight / 2f
        rect.set(area.left.toFloat(), area.top.toFloat(), area.right.toFloat(), area.top + barHeight)
        fill.color = TRACK
        canvas.drawRoundRect(rect, radius, radius, fill)
        if (media == null) return

        val duration = media.position.durationMs
        if (duration > 0) {
            val fraction = (positionMs.toFloat() / duration).coerceIn(0f, 1f)
            rect.right = rect.left + rect.width() * fraction
            fill.color = Color.WHITE
            canvas.drawRoundRect(rect, radius, radius, fill)
        }
        if (!times) return

        text.typeface = Typeface.DEFAULT
        text.textSize = sp(13f)
        text.color = SECONDARY
        val lineTop = area.top + barHeight + sp(6f)
        val line = sp(16f)
        val half = area.width / 2f
        drawLine(canvas, PlaybackPosition.format(positionMs), area.left.toFloat(), area.left + half, lineTop, line, center = false)
        if (duration > 0) {
            val value = PlaybackPosition.format(duration)
            val width = text.measureText(value)
            drawLine(canvas, value, area.right - min(width, half), area.right.toFloat(), lineTop, line, center = false)
        }
    }

    /** Album art cropped to a rounded square, or a note on a grey square without any. */
    private fun drawArt(canvas: Canvas, art: Bitmap?, area: PixelRect, corner: Float) {
        val target = rectOf(area)
        if (art != null && !art.isRecycled && art.width > 0 && art.height > 0) {
            val scale = max(target.width() / art.width, target.height() / art.height)
            matrix.setScale(scale, scale)
            matrix.postTranslate(
                target.left + (target.width() - art.width * scale) / 2f,
                target.top + (target.height() - art.height * scale) / 2f,
            )
            val shader = BitmapShader(art, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            shader.setLocalMatrix(matrix)
            artPaint.shader = shader
            canvas.drawRoundRect(target, corner, corner, artPaint)
            artPaint.shader = null
            return
        }
        fill.color = BUTTON
        canvas.drawRoundRect(target, corner, corner, fill)
        drawIcon(canvas, Icon.MUSIC, target.centerX(), target.centerY(), target.width() * 0.4f, PLACEHOLDER_ICON)
    }

    private fun drawRoundButton(
        canvas: Canvas,
        area: PixelRect,
        background: Int,
        icon: Icon,
        iconSize: Float,
        iconColor: Int,
        enabled: Boolean,
        pressed: Boolean,
    ) {
        val cx = area.left + area.width / 2f
        val cy = area.top + area.height / 2f
        val radius = min(area.width, area.height) / 2f
        val alpha = if (enabled) 255 else DISABLED_ALPHA
        fill.color = background
        fill.alpha = alpha
        canvas.drawCircle(cx, cy, radius, fill)
        if (pressed) {
            fill.color = PRESSED_DARK
            canvas.drawCircle(cx, cy, radius, fill)
        }
        fill.alpha = 255
        drawIcon(canvas, icon, cx, cy, iconSize, iconColor, alpha)
    }

    /** Draws a 24-unit [icon] centred on ([cx], [cy]) at [size] pixels. */
    private fun drawIcon(canvas: Canvas, icon: Icon, cx: Float, cy: Float, size: Float, color: Int, alpha: Int = 255) {
        val scale = size / ICON_UNITS
        canvas.save()
        canvas.translate(cx - size / 2f, cy - size / 2f)
        canvas.scale(scale, scale)
        val paint = if (icon.filled) iconFill else iconStroke
        paint.color = color
        paint.alpha = alpha * Color.alpha(color) / 255
        if (!icon.filled) paint.strokeWidth = ICON_STROKE
        canvas.drawPath(icon.path, paint)
        canvas.restore()
    }

    /**
     * One line of text, ellipsized to fit between [left] and [right] and
     * centred vertically in a [height]-pixel line starting at [top].
     */
    private fun drawLine(
        canvas: Canvas,
        value: String,
        left: Float,
        right: Float,
        top: Float,
        height: Float,
        center: Boolean,
    ) {
        val width = right - left
        if (width <= 0f || value.isEmpty()) return
        val shown = TextUtils.ellipsize(value, text, width, TextUtils.TruncateAt.END).toString()
        val metrics = text.fontMetrics
        val baseline = top + (height - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
        val x = if (center) left + (width - text.measureText(shown)) / 2f else left
        canvas.drawText(shown, x, baseline, text)
    }

    private fun drawCentred(canvas: Canvas, value: String, area: PixelRect) {
        drawLine(canvas, value, area.left.toFloat(), area.right.toFloat(), area.top.toFloat(), area.height.toFloat(), center = true)
    }

    private fun rectOf(r: PixelRect) = RectF(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())

    /** The dashboard's icons, as 24x24 vector paths (the same shapes as the design mockups). */
    private enum class Icon(data: String, val filled: Boolean) {
        MAPS("M12 3l7 18-7-4-7 4z", filled = true),
        MUSIC(
            "M9 18V6l10-2v12" +
                "M4 18a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0" +
                "M14 16a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0",
            filled = false,
        ),
        EXPAND("M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5", filled = false),
        SPLIT("M5 5h14a2 2 0 0 1 2 2v10a2 2 0 0 1 -2 2H5a2 2 0 0 1 -2 -2V7a2 2 0 0 1 2 -2zM15 5v14", filled = false),
        EXIT("M10 4H6a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h4M15 8l4 4-4 4M19 12H9", filled = false),
        MESSAGES(
            "M5 4.5h14a1.5 1.5 0 0 1 1.5 1.5v9.5a1.5 1.5 0 0 1 -1.5 1.5H10l-5 4v-4H5a1.5 1.5 0 0 1 -1.5 -1.5V6A1.5 1.5 0 0 1 5 4.5z",
            filled = false,
        ),
        PLAY("M8 5.5v13l11-6.5z", filled = true),
        PAUSE("M6 5h4v14H6zM14 5h4v14h-4z", filled = true),
        NEXT("M5.5 6v12l9-6zM16 6h2.5v12H16z", filled = true),
        PREVIOUS("M18.5 6v12l-9-6zM5.5 6h2.5v12H5.5z", filled = true),
        ;

        val path: Path = PathParser.createPathFromPathData(data)
    }

    private companion object {
        const val TAG = "rustauto"
        const val ICON_UNITS = 24f
        const val ICON_STROKE = 2f
        const val DISABLED_ALPHA = 100
        const val PAINTS_PER_LOG = 60

        val RAIL = Color.rgb(10, 11, 13)
        val RAIL_ACTIVE = Color.rgb(35, 50, 71)
        val COLUMN = Color.rgb(16, 18, 21)
        val PANEL = Color.rgb(28, 30, 34)
        val CARD = Color.rgb(32, 33, 36)
        val BUTTON = Color.rgb(44, 47, 53)
        val TRACK = Color.rgb(60, 64, 67)
        val ICON = Color.rgb(232, 234, 237)
        val ICON_ACTIVE = Color.rgb(138, 180, 248)
        val SECONDARY = Color.rgb(189, 193, 198)
        val DARK_ICON = Color.rgb(32, 33, 36)
        val PLACEHOLDER_ICON = Color.rgb(95, 99, 104)
        val SHADOW = Color.argb(110, 0, 0, 0)
        val PRESSED_LIGHT = Color.argb(48, 255, 255, 255)
        val PRESSED_DARK = Color.argb(56, 0, 0, 0)
    }
}
