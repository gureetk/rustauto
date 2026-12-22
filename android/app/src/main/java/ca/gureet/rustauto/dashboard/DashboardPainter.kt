package ca.gureet.rustauto.dashboard

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Rect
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
import ca.gureet.rustauto.phone.PhoneIcon
import ca.gureet.rustauto.theme.Appearance
import ca.gureet.rustauto.theme.ArtBackdrop
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.Motion
import ca.gureet.rustauto.theme.WidgetCards
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The real apps' icons on the rail, as circles; null draws a plain icon instead. */
data class RailIcons(
    val maps: Bitmap? = null,
    val music: Bitmap? = null,
    val messages: Bitmap? = null,
)

/** The phone's battery and connection, under the rail's clock. */
data class PhoneStatus(
    /** 0 to 100, or null if unknown. */
    val battery: Int?,
    val charging: Boolean,
    val network: Network,
    /** Signal bars, 0 to 4. */
    val bars: Int,
) {
    enum class Network { NONE, WIFI, MOBILE }
}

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
    /** The app launcher is open: only the rail is painted, with the apps button lit. */
    val launcherOpen: Boolean = false,
    /** The phone screen is open: only the rail is painted, with the apps button lit (the phone is one of its tiles). */
    val phoneOpen: Boolean = false,
    /**
     * A call is on and the phone screen isn't showing: the clock gives way
     * to a green chip with the call's time ([call], empty while it rings or
     * dials), which opens the phone screen. Null with no call.
     */
    val call: String? = null,
    /** Conversations with unread messages, shown on the rail's messages button (Milestone 6). */
    val unread: Int = 0,
    /** The message panel is open: the messages button is lit. */
    val messagesOpen: Boolean = false,
    /** How opaque the turn card's backgrounds are, 0 to 1 (a setting); the arrow and text always are. */
    val turnCardOpacity: Float = 1f,
    /** How opaque the split-screen player's background is, 0 to 1 (a setting); its text and buttons always are. */
    val playerOpacity: Float = 1f,
    /** The phone's battery and signal, or null before they're read. */
    val status: PhoneStatus? = null,
    /** A message banner has the player's place: the player resizes in step with it coming and going. */
    val banner: Boolean = false,
    val theme: CarTheme = CarTheme.NIGHT,
    val icons: RailIcons = RailIcons(),
)

/**
 * Paints the dashboard's widgets over the car app's map: the rail pill with
 * the clock and buttons, the music player (card, strip or mini player) on
 * its blurred album art, and the navigation card. Everything else stays
 * transparent, so the map shows through. While a media app is full screen
 * (Milestone 7), only the rail.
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
    private val cards = WidgetCards()
    private val backdrop = ArtBackdrop()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val iconStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val rect = RectF()
    private val bounds = Rect()
    private val fan = Path()
    private var fanCorners = CornerPathEffect(1f)
    private var fanCornersUnit = 0f
    private val regular = Typeface.create(Typeface.DEFAULT, 400, false)
    private val medium = Typeface.create(Typeface.DEFAULT, 500, false)
    private val semibold = Typeface.create(Typeface.DEFAULT, 600, false)
    private val bold = Typeface.create(Typeface.DEFAULT, 700, false)

    private var paints = 0
    private var paintNanos = 0L
    private var slowestNanos = 0L

    /** Sets what to paint next. Any thread. */
    fun show(next: DashboardFrame?) {
        frame.set(next)
    }

    override fun needsPaint(): Boolean = painted.get() != frame.get() || resizing(SystemClock.uptimeMillis())

    // The player growing or shrinking as a message banner comes or goes, with the banner's
    // timing and curve, so the two move together. GL thread only.
    private var drawnPlayer: PlayerSlots? = null
    private var resizeFrom: PlayerSlots? = null
    private var resizeStartMs = 0L
    private var resizeMs = 0L
    private var resizeCurve = Motion.EMPHASIZED_DECELERATE
    private var lastBanner = false

    private fun resizing(nowMs: Long): Boolean = resizeFrom != null && nowMs < resizeStartMs + resizeMs + FRAME_MS

    /** The player to draw now: on its way to [target] while a resize runs. */
    private fun player(f: DashboardFrame, target: PlayerSlots?, nowMs: Long): PlayerSlots? {
        val drawn = drawnPlayer
        if (f.banner != lastBanner) {
            lastBanner = f.banner
            resizeFrom = if (drawn != null && target != null && drawn != target && !Motion.reduced) drawn else null
            resizeStartMs = nowMs
            resizeMs = if (f.banner) Motion.ENTER_MS else Motion.EXIT_MS
            resizeCurve = if (f.banner) Motion.EMPHASIZED_DECELERATE else Motion.EMPHASIZED_ACCELERATE
        }
        val from = resizeFrom
        val shown = if (from == null || target == null) {
            target
        } else {
            val t = ((nowMs - resizeStartMs).toFloat() / resizeMs).coerceIn(0f, 1f)
            if (t >= 1f) resizeFrom = null
            from.towards(target, resizeCurve.at(t))
        }
        drawnPlayer = shown
        return shown
    }

    /** The widgets fading in and rising [Motion.APPEAR_SLIDE_DP] when the car screen starts. GL thread. */
    private val appear = Appearance(enterMs = Motion.APPEAR_MS)

    override fun motion(nowMs: Long): CanvasLayer.LayerMotion {
        val current = painted.get() ?: return CanvasLayer.LayerMotion.NONE
        if (!appear.shown) appear.show(nowMs)
        if (!appear.running(nowMs)) return CanvasLayer.LayerMotion.NONE
        val v = appear.value(nowMs)
        val rise = if (Motion.reduced) 0f else (1f - v) * Motion.APPEAR_SLIDE_DP * current.layout.density
        return CanvasLayer.LayerMotion(v, dy = rise.roundToInt())
    }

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
        if (f.mediaOpen || f.launcherOpen || f.phoneOpen) {
            drawRail(canvas, f)
            return
        }
        f.navigation?.let { turnCards.draw(canvas, it, layout.nav, f.theme, f.turnCardOpacity) }
        player(f, layout.player, SystemClock.uptimeMillis())?.let { slots ->
            if (!slots.mini || f.media != null) drawPlayer(canvas, f, slots)
        }
        drawRail(canvas, f)
    }

    /**
     * The rail: a pill with the clock, then the navigation app, the music
     * app and the messaging app as round icons, and the split/full toggle and
     * exit at the far end. The lit button gets a round tonal highlight.
     */
    private fun drawRail(canvas: Canvas, f: DashboardFrame) {
        val layout = f.layout
        val theme = f.theme
        val pill = rectOf(layout.rail)
        val radius = min(pill.width(), pill.height()) / 2f
        cards.draw(canvas, pill, radius, theme, layout.px(1f))

        text.typeface = semibold
        text.textSize = layout.px(19f)
        text.color = theme.onSurface
        text.fontFeatureSettings = "tnum"
        val clock = layout.clock
        val status = f.status
        val call = f.call
        if (call != null) {
            drawCallChip(canvas, layout, call, clock)
        } else if (status == null) {
            drawCentred(canvas, f.clock, clock)
        } else {
            drawClockWithStatus(canvas, layout, f.clock, status, clock, theme)
        }
        text.fontFeatureSettings = null

        for (hit in layout.railButtons) {
            val area = rectOf(hit.rect)
            val cx = area.centerX()
            val cy = area.centerY()
            val cell = min(area.width(), area.height()) / 2f
            val active = when {
                f.launcherOpen || f.phoneOpen -> hit.control == Control.APPS
                f.messagesOpen -> hit.control == Control.MESSAGES
                f.mediaOpen -> hit.control == Control.MUSIC
                else -> hit.control == Control.MAPS && layout.mode == DashboardMode.FULL
            }
            if (active) {
                fill.color = theme.surfaceTonal
                canvas.drawCircle(cx, cy, cell, fill)
            }
            if (f.pressed == hit.control) {
                fill.color = theme.pressed
                canvas.drawCircle(cx, cy, cell, fill)
            }
            val appIcon = layout.px(RAIL_APP_ICON_DP)
            when (hit.control) {
                Control.MAPS -> drawAppIcon(canvas, f.icons.maps, Icon.MAPS, cx, cy, appIcon, theme, active)
                Control.MUSIC -> drawAppIcon(canvas, f.icons.music, Icon.MUSIC, cx, cy, appIcon, theme, active)
                Control.MESSAGES -> drawAppIcon(canvas, f.icons.messages, Icon.MESSAGES, cx, cy, appIcon, theme, active)
                // The music screen is full screen too, so the toggle leads back to split screen.
                Control.TOGGLE -> {
                    val icon = if (f.mediaOpen || f.launcherOpen || f.phoneOpen || layout.mode == DashboardMode.FULL) Icon.SPLIT else Icon.EXPAND
                    drawIcon(canvas, icon, cx, cy, layout.px(26f), theme.onSurface)
                }
                Control.APPS -> drawIcon(canvas, Icon.APPS, cx, cy, layout.px(26f), theme.onSurface)
                Control.VOICE -> {
                    fill.color = theme.surfaceTonal
                    canvas.drawCircle(cx, cy, appIcon / 2f, fill)
                    drawIcon(canvas, Icon.MIC, cx, cy, appIcon * 0.55f, theme.onSurface)
                }
                Control.RESTART_PICTURE -> drawIcon(canvas, Icon.RESTART, cx, cy, layout.px(26f), theme.onSurface)
                Control.EXIT -> drawIcon(canvas, Icon.EXIT, cx, cy, layout.px(26f), theme.onSurface)
                Control.PREVIOUS, Control.PLAY_PAUSE, Control.NEXT, Control.OPEN_PLAYER, Control.END_NAVIGATION -> continue
            }
            if (hit.control == Control.MESSAGES && f.unread > 0) drawBadge(canvas, layout, theme, area, f.unread)
        }
    }

    /** An app's round icon, or [fallback] on a round tonal backing of the same size. */
    private fun drawAppIcon(
        canvas: Canvas,
        bitmap: Bitmap?,
        fallback: Icon,
        cx: Float,
        cy: Float,
        size: Float,
        theme: CarTheme,
        active: Boolean,
    ) {
        if (bitmap != null && !bitmap.isRecycled) {
            rect.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)
            canvas.drawBitmap(bitmap, null, rect, bitmapPaint)
            return
        }
        fill.color = if (active) theme.surface else theme.surfaceTonal
        canvas.drawCircle(cx, cy, size / 2f, fill)
        drawIcon(canvas, fallback, cx, cy, size * 0.55f, theme.onSurface)
    }

    /** The number of unread conversations in a small pill on the messages button's corner. */
    private fun drawBadge(canvas: Canvas, layout: DashboardLayout, theme: CarTheme, button: RectF, count: Int) {
        val label = if (count > 9) "9+" else count.toString()
        text.typeface = bold
        text.textSize = layout.px(13f)
        val height = layout.px(20f)
        val width = max(height, text.measureText(label) + layout.px(10f))
        val inset = layout.px(1f)
        rect.set(button.right - inset - width, button.top + inset, button.right - inset, button.top + inset + height)
        fill.color = theme.error
        canvas.drawRoundRect(rect, height / 2f, height / 2f, fill)
        text.color = theme.onError
        drawLine(canvas, label, rect.left, rect.right, rect.top, height, center = true)
    }

    /**
     * The music player on its blurred album art: the split-screen card or
     * strip (app, art, title, artist, progress, buttons) or the mini player
     * (art, title, artist, buttons).
     */
    private fun drawPlayer(canvas: Canvas, f: DashboardFrame, slots: PlayerSlots) {
        val layout = f.layout
        val media = f.media
        fun sp(dp: Float): Float = layout.px(dp) * slots.scale
        val frameRect = rectOf(slots.frame)
        val corner = min(sp(slots.cornerDp), min(frameRect.width(), frameRect.height()) / 2f)
        // The split-screen card lets the map show through; the mini player stays solid.
        val opacity = if (slots.mini) 1f else f.playerOpacity
        // A see-through card has no shadow: it would show through as a dark smear.
        if (opacity >= 1f) cards.shadow(canvas, frameRect, corner, f.theme, layout.px(1f))
        backdrop.draw(canvas, media?.art, frameRect, corner, opacity)
        if (f.pressed == Control.OPEN_PLAYER) {
            fill.color = CarTheme.MUSIC_PRESSED
            canvas.drawRoundRect(frameRect, corner, corner, fill)
        }

        slots.source?.let { source -> drawSource(canvas, f, source, ::sp) }
        slots.art?.let { drawArt(canvas, media?.art, it, if (slots.mini) it.width / 2f else sp(slots.artCornerDp), f.theme, layout) }

        val title: String
        val subtitle: String
        if (media != null) {
            title = media.title.ifEmpty { media.appLabel }
            subtitle = media.artist
        } else {
            title = "Nothing playing"
            subtitle = if (f.mediaAccess) "Play music on your phone" else "Allow notification access in rustauto's car screen settings"
        }
        drawTitle(canvas, slots, title, subtitle, ::sp)

        slots.progress?.let { progress ->
            drawProgress(canvas, ::sp, media, f.positionMs, progress, slots.progressTimes)
        }

        val enabled = media != null
        if (slots.showPrevious) {
            drawSkip(canvas, slots.previous, Icon.PREVIOUS, sp(slots.skipIconDp), enabled, f.pressed == Control.PREVIOUS)
        }
        drawPlay(canvas, slots.playPause, media?.playing == true, sp(slots.playIconDp), enabled, f.pressed == Control.PLAY_PAUSE)
        drawSkip(canvas, slots.next, Icon.NEXT, sp(slots.skipIconDp), enabled, f.pressed == Control.NEXT)
    }

    /** The music app's round icon and name at the top of the card. */
    private fun drawSource(canvas: Canvas, f: DashboardFrame, source: PixelRect, sp: (Float) -> Float) {
        val size = sp(22f)
        val cx = source.left + size / 2f
        val cy = source.top + source.height / 2f
        val icon = f.icons.music
        if (icon != null && !icon.isRecycled) {
            rect.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)
            canvas.drawBitmap(icon, null, rect, bitmapPaint)
        } else {
            drawIcon(canvas, Icon.MUSIC, cx, cy, sp(16f), CarTheme.ON_MUSIC_VARIANT)
        }
        text.typeface = medium
        text.textSize = sp(15f)
        text.color = CarTheme.ON_MUSIC_VARIANT
        val label = f.media?.appLabel ?: "Music"
        drawLine(canvas, label, source.left + size + sp(8f), source.right.toFloat(), source.top.toFloat(), source.height.toFloat(), center = false)
    }

    /** Title over artist, or "Title · Artist" on one line; centred as a block in the mini player. */
    private fun drawTitle(canvas: Canvas, slots: PlayerSlots, title: String, subtitle: String, sp: (Float) -> Float) {
        val area = slots.text
        val left = area.left.toFloat()
        val right = area.right.toFloat()
        val titleLine = sp(slots.titleLineDp)
        if (slots.oneLine) {
            text.typeface = semibold
            text.textSize = sp(slots.titleDp)
            text.color = CarTheme.ON_MUSIC
            val head = if (subtitle.isEmpty()) title else "$title · "
            val shownHead = TextUtils.ellipsize(head, text, right - left, TextUtils.TruncateAt.END).toString()
            drawLine(canvas, shownHead, left, right, area.top.toFloat(), titleLine, center = false)
            val used = text.measureText(shownHead)
            if (subtitle.isNotEmpty() && shownHead == head) {
                text.typeface = regular
                text.color = CarTheme.ON_MUSIC_VARIANT
                drawLine(canvas, subtitle, left + used, right, area.top.toFloat(), titleLine, center = false)
            }
            return
        }
        val artistLine = if (subtitle.isNotEmpty()) sp(slots.artistLineDp) else 0f
        val centred = slots.mini || slots.centreText
        val top = if (centred) area.top + (area.height - titleLine - artistLine) / 2f else area.top.toFloat()
        text.typeface = semibold
        text.textSize = sp(slots.titleDp)
        text.color = CarTheme.ON_MUSIC
        drawLine(canvas, title, left, right, top, titleLine, center = false)
        if (artistLine > 0f) {
            text.typeface = regular
            text.textSize = sp(slots.artistDp)
            text.color = CarTheme.ON_MUSIC_VARIANT
            drawLine(canvas, subtitle, left, right, top + titleLine, artistLine, center = false)
        }
    }

    /** A thin bar with a round thumb, and the elapsed and total times under its ends if [times]. */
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
        fill.color = CarTheme.MUSIC_TRACK
        canvas.drawRoundRect(rect, radius, radius, fill)
        if (media == null) return

        val duration = media.position.durationMs
        if (duration > 0) {
            val fraction = (positionMs.toFloat() / duration).coerceIn(0f, 1f)
            rect.right = rect.left + rect.width() * fraction
            fill.color = CarTheme.ON_MUSIC
            canvas.drawRoundRect(rect, radius, radius, fill)
            canvas.drawCircle(rect.right, rect.centerY(), sp(6f), fill)
        }
        if (!times) return

        text.typeface = medium
        text.textSize = sp(14f)
        text.color = CarTheme.ON_MUSIC_VARIANT
        text.fontFeatureSettings = "tnum"
        val lineTop = area.top + sp(12f)
        val line = sp(16f)
        val half = area.width / 2f
        drawLine(canvas, PlaybackPosition.format(positionMs), area.left.toFloat(), area.left + half, lineTop, line, center = false)
        if (duration > 0) {
            val value = PlaybackPosition.format(duration)
            val width = text.measureText(value)
            drawLine(canvas, value, area.right - min(width, half), area.right.toFloat(), lineTop, line, center = false)
        }
        text.fontFeatureSettings = null
    }

    /** Album art cropped to a rounded square (a circle on the mini player), or a note without any. */
    private fun drawArt(canvas: Canvas, art: Bitmap?, area: PixelRect, corner: Float, theme: CarTheme, layout: DashboardLayout) {
        val target = rectOf(area)
        cards.shadow(canvas, target, corner, theme, layout.px(0.6f))
        if (art != null && !art.isRecycled && art.width > 0 && art.height > 0) {
            val scale = max(target.width() / art.width, target.height() / art.height)
            matrix.setScale(scale, scale)
            matrix.postTranslate(
                target.left + (target.width() - art.width * scale) / 2f,
                target.top + (target.height() - art.height * scale) / 2f,
            )
            val shader = BitmapShader(art, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            shader.setLocalMatrix(matrix)
            bitmapPaint.shader = shader
            canvas.drawRoundRect(target, corner, corner, bitmapPaint)
            bitmapPaint.shader = null
            return
        }
        fill.color = ART_PLACEHOLDER
        canvas.drawRoundRect(target, corner, corner, fill)
        drawIcon(canvas, Icon.MUSIC, target.centerX(), target.centerY(), target.width() * 0.4f, CarTheme.ON_MUSIC_VARIANT)
    }

    /** Previous or next: a white icon on no background, with a light circle while pressed. */
    private fun drawSkip(canvas: Canvas, area: PixelRect, icon: Icon, iconSize: Float, enabled: Boolean, pressed: Boolean) {
        val cx = area.left + area.width / 2f
        val cy = area.top + area.height / 2f
        canvas.save()
        // A pressed button shrinks a little under the finger, with a tone over it.
        if (pressed) canvas.scale(Motion.PRESSED_SCALE, Motion.PRESSED_SCALE, cx, cy)
        if (pressed) {
            fill.color = CarTheme.MUSIC_PRESSED
            canvas.drawCircle(cx, cy, min(area.width, area.height) / 2f, fill)
        }
        drawIcon(canvas, icon, cx, cy, iconSize, CarTheme.ON_MUSIC, if (enabled) 255 else DISABLED_ALPHA)
        canvas.restore()
    }

    /** Play/Pause: the accent circle, the same on every theme because it sits on the art. */
    private fun drawPlay(canvas: Canvas, area: PixelRect, playing: Boolean, iconSize: Float, enabled: Boolean, pressed: Boolean) {
        val cx = area.left + area.width / 2f
        val cy = area.top + area.height / 2f
        val radius = min(area.width, area.height) / 2f
        val alpha = if (enabled) 255 else DISABLED_ALPHA
        canvas.save()
        if (pressed) canvas.scale(Motion.PRESSED_SCALE, Motion.PRESSED_SCALE, cx, cy)
        fill.color = CarTheme.MUSIC_PLAY
        fill.alpha = alpha
        canvas.drawCircle(cx, cy, radius, fill)
        if (pressed) {
            fill.color = PRESSED_ON_ACCENT
            canvas.drawCircle(cx, cy, radius, fill)
        }
        drawIcon(canvas, if (playing) Icon.PAUSE else Icon.PLAY, cx, cy, iconSize, CarTheme.ON_MUSIC_PLAY, alpha)
        canvas.restore()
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

    /**
     * The time over the phone's signal and battery, as one block centred in
     * the clock's place: the digits, [STATUS_GAP_DP], then a row of icons
     * [STATUS_ICON_DP] tall sharing one centre line.
     */
    private fun drawClockWithStatus(canvas: Canvas, layout: DashboardLayout, time: String, s: PhoneStatus, clock: PixelRect, theme: CarTheme) {
        val u = layout.px(1f)
        text.getTextBounds(time, 0, time.length, bounds)
        val digits = bounds.height().toFloat()
        val icons = STATUS_ICON_DP * u
        val gap = STATUS_GAP_DP * u
        val top = clock.top + (clock.height - (digits + gap + icons)) / 2f
        canvas.drawText(time, clock.left + (clock.width - text.measureText(time)) / 2f, top - bounds.top, text)
        drawStatus(canvas, s, clock.left + clock.width / 2f, top + digits + gap + icons / 2f, u, theme)
    }

    /**
     * The signal (a Wi-Fi fan, or four mobile bars) and the battery, centred
     * on ([cx], [cy]) with [STATUS_ICON_GAP_DP] between them, each in its own
     * width so neither runs into the other.
     */
    private fun drawStatus(canvas: Canvas, s: PhoneStatus, cx: Float, cy: Float, u: Float, theme: CarTheme) {
        val on = theme.onSurfaceVariant
        val off = (on and 0x00FFFFFF) or 0x55000000
        val h = STATUS_ICON_DP * u
        val wifi = s.network == PhoneStatus.Network.WIFI
        // A 90 degree fan r tall is r * sqrt(2) wide.
        val signalW = if (wifi) h * 1.414f else 4 * BAR_DP * u + 3 * BAR_GAP_DP * u
        val batteryW = BATTERY_DP * u
        val gap = STATUS_ICON_GAP_DP * u
        val left = cx - (signalW + gap + batteryW) / 2f
        val bottom = cy + h / 2f
        fill.style = Paint.Style.FILL
        if (wifi) {
            // A fan from its point at the bottom, as Android's status bar draws it: dim, lit out to the signal's level.
            val ox = left + signalW / 2f
            // Softly rounded corners, as the status bar's.
            if (fanCornersUnit != u) {
                fanCorners = CornerPathEffect(1.2f * u)
                fanCornersUnit = u
            }
            fill.pathEffect = fanCorners
            fill.color = off
            drawFan(canvas, ox, bottom, h)
            val bars = s.bars.coerceIn(0, 4)
            if (bars > 0) {
                fill.color = on
                drawFan(canvas, ox, bottom, h * (0.2f + 0.2f * bars))
            }
            fill.pathEffect = null
        } else {
            val barW = BAR_DP * u
            for (i in 0 until 4) {
                fill.color = if (s.network == PhoneStatus.Network.MOBILE && s.bars > i) on else off
                val x = left + i * (BAR_DP + BAR_GAP_DP) * u
                rect.set(x, bottom - h * (0.4f + 0.2f * i), x + barW, bottom)
                canvas.drawRoundRect(rect, 0.6f * u, 0.6f * u, fill)
            }
        }
        // The battery: an outline, its tip, and the charge inside.
        val bl = left + signalW + gap
        val bh = 9f * u
        val body = batteryW - 2f * u
        iconStroke.color = on
        iconStroke.strokeWidth = 1.2f * u
        rect.set(bl, cy - bh / 2f, bl + body, cy + bh / 2f)
        canvas.drawRoundRect(rect, 2f * u, 2f * u, iconStroke)
        fill.color = on
        rect.set(bl + body + 0.4f * u, cy - 2f * u, bl + batteryW, cy + 2f * u)
        canvas.drawRoundRect(rect, 0.8f * u, 0.8f * u, fill)
        val level = (s.battery ?: 0).coerceIn(0, 100) / 100f
        val inner = body - 3.2f * u
        fill.color = if (!s.charging && (s.battery ?: 100) <= 15) theme.error else on
        rect.set(bl + 1.6f * u, cy - bh / 2f + 1.6f * u, bl + 1.6f * u + inner * level, cy + bh / 2f - 1.6f * u)
        if (level > 0f) canvas.drawRoundRect(rect, 1f * u, 1f * u, fill)
    }

    /** A 90 degree fan of radius [r] pointing down at ([ox], [oy]). */
    private fun drawFan(canvas: Canvas, ox: Float, oy: Float, r: Float) {
        fan.rewind()
        fan.moveTo(ox, oy)
        rect.set(ox - r, oy - r, ox + r, oy + r)
        fan.arcTo(rect, 225f, 90f)
        fan.close()
        canvas.drawPath(fan, fill)
    }

    /**
     * The clock's place during a call the phone screen isn't showing: a green
     * chip with a handset over the call's time ([time], or just a bigger
     * handset while it rings or dials). Tapping it opens the phone screen.
     */
    private fun drawCallChip(canvas: Canvas, layout: DashboardLayout, time: String, clock: PixelRect) {
        val inset = layout.px(6f)
        rect.set(clock.left + inset, clock.top + inset, clock.right - inset, clock.bottom - inset)
        if (rect.width() <= 0f || rect.height() <= 0f) return
        fill.color = PhoneIcon.GREEN
        canvas.drawRoundRect(rect, layout.px(16f), layout.px(16f), fill)
        fill.color = Color.WHITE
        val cx = rect.centerX()
        if (time.isEmpty()) {
            PhoneIcon.CALL.draw(canvas, cx, rect.centerY(), layout.px(22f), fill)
            return
        }
        val glyph = layout.px(16f)
        val lineHeight = layout.px(18f)
        val top = rect.centerY() - (glyph + lineHeight) / 2f
        PhoneIcon.CALL.draw(canvas, cx, top + glyph / 2f, glyph, fill)
        val size = text.textSize
        val colour = text.color
        text.textSize = layout.px(14f)
        text.color = Color.WHITE
        drawLine(canvas, time, rect.left, rect.right, top + glyph, lineHeight, center = true)
        text.textSize = size
        text.color = colour
    }

    private fun drawCentred(canvas: Canvas, value: String, area: PixelRect) {
        drawLine(canvas, value, area.left.toFloat(), area.right.toFloat(), area.top.toFloat(), area.height.toFloat(), center = true)
    }

    private fun rectOf(r: PixelRect) = RectF(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())

    /** The dashboard's icons, as 24x24 vector paths (the same shapes as the design mockups). */
    private enum class Icon(data: String, val filled: Boolean) {
        MAPS("M12 3.5l7 17-7-4.2-7 4.2z", filled = true),
        MUSIC(
            "M9 18V6l10-2v12" +
                "M4 18a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0" +
                "M14 16a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0",
            filled = false,
        ),
        EXPAND("M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5", filled = false),
        SPLIT("M5 5h14a2 2 0 0 1 2 2v10a2 2 0 0 1 -2 2H5a2 2 0 0 1 -2 -2V7a2 2 0 0 1 2 -2zM15 5v14", filled = false),
        EXIT("M10 4H6a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h4M15 8l4 4-4 4M19 12H9", filled = false),
        RESTART("M20.8 5.6v4.8h-4.8M18.8 14.4a7.2 7.2 0 1 1 -1.7 -7.5L20.8 10.4", filled = false),
        APPS(
            "M4 4h4v4H4zM10 4h4v4h-4zM16 4h4v4h-4zM4 10h4v4H4zM10 10h4v4h-4zM16 10h4v4h-4z" +
                "M4 16h4v4H4zM10 16h4v4h-4zM16 16h4v4h-4z",
            filled = true,
        ),
        MESSAGES("M5 4.5h14a2 2 0 0 1 2 2v9a2 2 0 0 1 -2 2h-8.5L5 21v-3.5a2 2 0 0 1 -2 -2v-9a2 2 0 0 1 2 -2z", filled = true),
        MIC(
            "M12 3a3 3 0 0 0 -3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0 -3 -3z" +
                "M6 11a6 6 0 0 0 12 0M12 17v4M9 21h6",
            filled = false,
        ),
        PLAY("M8 5.5v13l11-6.5z", filled = true),
        PAUSE("M7 5h4v14H7zM13 5h4v14h-4z", filled = true),
        NEXT("M6 5l9 7-9 7zM17 5h2v14h-2z", filled = true),
        PREVIOUS("M18 5l-9 7 9 7zM5 5h2v14H5z", filled = true),
        ;

        val path: Path = PathParser.createPathFromPathData(data)
    }

    private companion object {
        /** The rail's signal and battery icons: their height, the space above them, between them, and their parts. */
        const val STATUS_ICON_DP = 11f
        const val STATUS_GAP_DP = 7f
        const val STATUS_ICON_GAP_DP = 6f
        const val BAR_DP = 2.4f
        const val BAR_GAP_DP = 1.2f
        const val BATTERY_DP = 19f

        const val TAG = "rustauto"
        const val ICON_UNITS = 24f
        const val ICON_STROKE = 2f
        const val DISABLED_ALPHA = 100
        const val PAINTS_PER_LOG = 60

        /** One more frame after a resize's end, so its last step is painted. */
        const val FRAME_MS = 17L
        /** The apps' round icons on the rail. */
        const val RAIL_APP_ICON_DP = 40f

        const val ART_PLACEHOLDER = 0x33FFFFFF
        const val PRESSED_ON_ACCENT = 0x24000000
    }
}
