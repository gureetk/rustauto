package ca.gureet.rustauto.launcher

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import ca.gureet.rustauto.LogNames
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.dashboard.TouchMapping
import ca.gureet.rustauto.messages.MessageSettings
import ca.gureet.rustauto.messages.MessagingApp
import ca.gureet.rustauto.messages.MessagingApps
import ca.gureet.rustauto.phone.PhoneIcon
import ca.gureet.rustauto.theme.AppIcons
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.CardMotion
import ca.gureet.rustauto.theme.DragScroll
import ca.gureet.rustauto.theme.Motion
import ca.gureet.rustauto.theme.PressMotion
import ca.gureet.rustauto.theme.WidgetCards
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The app launcher: a grid of the phone's car apps (navigation apps first),
 * the phone, the messaging apps, the media apps, and the car's own screen,
 * opened from the rail's apps button. Picking a car app switches the
 * session's map to it, picking a media app opens it on the media screen, a
 * messaging app opens its conversations in the message panel, and the phone
 * tile opens the phone screen ([onPick] does each, given the tile's icon so
 * the screen can grow out of it). A messaging app's tile shows how many of
 * its conversations are unread ([unread]).
 *
 * Finding the messaging apps reads every installed app's metadata, so it
 * runs on a background thread when the launcher is made and each time it
 * opens; the grid shows the last list found, and takes a new one in if the
 * apps changed. The car apps and media apps come from [InstalledApps], which
 * reads them in the background too.
 *
 * A grid with more apps than fit scrolls, and flings, under one finger
 * ([DragScroll]).
 *
 * Main thread only; [LauncherPainter] paints it on the GL thread.
 */
class AppLauncher(
    private val context: Context,
    private val painter: LauncherPainter,
    private val installed: InstalledApps,
    private val onPick: (entry: LauncherEntry, icon: PixelRect?) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val icons = AppIcons(context)
    private val scroller = DragScroll()
    private val hasPhone = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
    private var entries: List<LauncherEntry> = emptyList()
    private var carEntries: List<LauncherEntry.CarApp> = emptyList()
    private var mediaEntries: List<LauncherEntry.MediaApp> = emptyList()
    private var messagingApps: List<MessagingApp> = emptyList()
    private var findingMessagingApps = false
    private var area: PixelRect? = null
    private var density = 1f
    private var uiScale = 1f
    private var pressed: Int? = null
    private var openedAt = 0L

    /** The car app showing now and the media app last used: drawn with a ring. */
    private var currentCarApp: ComponentName? = null
    private var currentMedia: String? = null

    /** Moves a fling on by a frame, until it stops. */
    private val flingStep = object : Runnable {
        override fun run() {
            val l = layout ?: return
            if (!isOpen) return
            val moving = scroller.step(SystemClock.uptimeMillis(), l.maxScroll)
            relayout()
            if (moving) main.postDelayed(this, DragScroll.FRAME_MS)
        }
    }

    var layout: LauncherLayout? = null
        private set

    var isOpen = false
        private set

    var theme: CarTheme = CarTheme.NIGHT

    /** A call is on: the phone tile gets the ring. */
    var inCall = false

    /** Unread conversations per messaging app, for the tiles' badges. */
    var unread: Map<String, Int> = emptyMap()
        set(value) {
            if (value == field) return
            field = value
            render()
        }

    init {
        findMessagingApps()
    }

    /**
     * Opens the grid, growing out of [from] (the rail's apps button).
     */
    fun open(carApp: ComponentName?, mediaApp: String?, from: PixelRect?) {
        isOpen = true
        currentCarApp = carApp
        currentMedia = mediaApp
        takeInstalledApps()
        entries = buildEntries()
        pressed = null
        scroller.reset()
        main.removeCallbacks(flingStep)
        openedAt = SystemClock.uptimeMillis()
        painter.openFrom(from)
        Log.i(
            TAG,
            "launcher: open, ${carEntries.size} car apps, ${entries.count { it is LauncherEntry.MessagingApp }} messaging apps, " +
                "${mediaEntries.size} media apps${if (hasPhone) ", phone" else ""}",
        )
        relayout()
        // An app installed, or seen posting a message, since the last look.
        findMessagingApps()
    }

    private fun takeInstalledApps() {
        carEntries = installed.carApps.map { LauncherEntry.CarApp(it.component, it.label) }
        mediaEntries = installed.mediaApps.map { LauncherEntry.MediaApp(it.packageName, it.label) }
    }

    /** [InstalledApps] read the apps again: an open grid takes them in. */
    fun onAppsChanged() {
        if (!isOpen) return
        takeInstalledApps()
        updateEntries()
    }

    /** Shows the entries as they are now, if they changed. */
    private fun updateEntries() {
        val next = buildEntries()
        if (next == entries) return
        // Tiles move: a finger on one lets go of it.
        pressed = null
        entries = next
        relayout()
    }

    private fun buildEntries(): List<LauncherEntry> = LauncherEntry.list(
        car = carEntries,
        phone = if (hasPhone) LauncherEntry.Phone(PHONE_LABEL) else null,
        messaging = messagingApps.map { LauncherEntry.MessagingApp(it.packageName, it.label) },
        media = mediaEntries,
        muted = MessageSettings.mutedApps(context),
        carScreen = LauncherEntry.CarScreen(CAR_SCREEN_LABEL),
    )

    /** Looks for the messaging apps on a background thread; the grid takes the result in if it's open. */
    private fun findMessagingApps() {
        if (findingMessagingApps) return
        findingMessagingApps = true
        val appContext = context.applicationContext
        Thread({
            val found = try {
                MessagingApps.find(appContext)
            } catch (e: RuntimeException) {
                Log.w(TAG, "launcher: couldn't look for messaging apps", e)
                null
            }
            main.post {
                findingMessagingApps = false
                if (found == null || found == messagingApps) return@post
                messagingApps = found
                Log.i(TAG, "launcher: ${found.size} messaging apps")
                if (isOpen) updateEntries()
            }
        }, "rustauto-messaging-apps").start()
    }

    /** Puts the grid away: shrinking back, or, with [forApp], growing as the app it opened takes over. */
    fun close(forApp: Boolean = false) {
        if (!isOpen) return
        isOpen = false
        pressed = null
        scroller.cancel()
        main.removeCallbacks(flingStep)
        layout = null
        if (forApp) painter.leaveForApp()
        painter.show(null)
        Log.i(TAG, "launcher: closed")
    }

    /** Lays the grid out in [area] (everything beside the rail). */
    fun place(area: PixelRect, density: Float, uiScale: Float) {
        if (area == this.area && density == this.density && uiScale == this.uiScale) return
        this.area = area
        this.density = density
        this.uiScale = uiScale
        relayout()
    }

    /**
     * Whether a finger landing at ([x], [y]) is the launcher's: anywhere on
     * it while it's open. A finger landing on a moving grid only stops it.
     */
    fun press(x: Int, y: Int, timeMs: Long): Boolean {
        if (!isOpen) return false
        val caught = scroller.press(y, timeMs)
        main.removeCallbacks(flingStep)
        pressed = if (caught) null else layout?.hitTest(x, y)
        render()
        return true
    }

    /** A tile, for the log. */
    private fun describe(entry: LauncherEntry): String = when (entry) {
        is LauncherEntry.CarApp -> "car ${LogNames.app(entry.component.packageName)}"
        is LauncherEntry.MediaApp -> "media ${LogNames.app(entry.packageName)}"
        is LauncherEntry.MessagingApp -> "messaging ${LogNames.app(entry.packageName)}"
        is LauncherEntry.Phone -> "phone"
        is LauncherEntry.CarScreen -> "car screen"
    }

    /** A finger's move or release, in visible-area pixels. A tap is a release on the tile it pressed, without scrolling. */
    fun onTouch(action: Int, x: Int, y: Int, timeMs: Long) {
        val current = layout ?: return
        when (action) {
            TouchMapping.ACTION_RELEASE -> {
                val scrolled = scroller.release(timeMs, current.maxScroll, current.unit)
                val tapped = if (scrolled) null else pressed?.takeIf { current.hitTest(x, y) == it }
                pressed = null
                render()
                if (scroller.flinging) main.postDelayed(flingStep, DragScroll.FRAME_MS)
                tapped?.let { index ->
                    val entry = entries.getOrNull(index) ?: return@let
                    Log.i(TAG, "launcher: picked ${describe(entry)}")
                    onPick(entry, current.tile(index)?.icon)
                }
            }
            TouchMapping.ACTION_DRAG -> {
                val slop = (DragScroll.SLOP_DP * current.unit).roundToInt()
                if (scroller.drag(y, timeMs, current.maxScroll, slop)) {
                    pressed = null
                    relayout()
                } else if (pressed != null && current.hitTest(x, y) != pressed) {
                    pressed = null
                    render()
                }
            }
        }
    }

    fun cancel() {
        scroller.cancel()
        main.removeCallbacks(flingStep)
        if (pressed == null) return
        pressed = null
        render()
    }

    private fun relayout() {
        val a = area ?: return
        if (!isOpen) return
        val next = LauncherLayout.compute(a, density, uiScale, entries.size, scroller.offset)
        // The grid may have shrunk (a new area); keep the scroll inside it.
        if (next.scroll != scroller.offset) scroller.clamp(next.maxScroll)
        layout = next
        render()
    }

    /** Hands the painter what to draw now. */
    fun render() {
        val l = layout ?: return
        if (!isOpen) return
        val iconSize = l.tiles.firstOrNull()?.icon?.width ?: 0
        val tiles = l.tiles.mapNotNull { tile ->
            val entry = entries.getOrNull(tile.index) ?: return@mapNotNull null
            when (entry) {
                is LauncherEntry.CarApp -> LauncherPainter.Tile(
                    tile,
                    entry.label,
                    icons.circle(entry.component.packageName, iconSize),
                    current = entry.component == currentCarApp,
                )
                is LauncherEntry.MediaApp -> LauncherPainter.Tile(
                    tile,
                    entry.label,
                    icons.circle(entry.packageName, iconSize),
                    current = entry.packageName == currentMedia,
                )
                is LauncherEntry.MessagingApp -> LauncherPainter.Tile(
                    tile,
                    entry.label,
                    icons.circle(entry.packageName, iconSize),
                    current = false,
                    badge = unread[entry.packageName] ?: 0,
                )
                is LauncherEntry.Phone -> LauncherPainter.Tile(tile, entry.label, null, current = inCall, glyph = LauncherPainter.Glyph.PHONE)
                is LauncherEntry.CarScreen -> LauncherPainter.Tile(tile, entry.label, null, current = false, glyph = LauncherPainter.Glyph.CAR_SCREEN)
            }
        }
        painter.show(LauncherPainter.Frame(l, tiles, pressed, theme, openedAt, entries.size))
    }

    private companion object {
        const val TAG = "rustauto"
        const val PHONE_LABEL = "Phone"
        const val CAR_SCREEN_LABEL = "Car screen"
    }
}

/**
 * Paints the [AppLauncher]'s card and tiles. Opening, the card grows out of
 * the apps button and the tiles come in one after another
 * ([Motion.cascadeDelay]); a pressed tile dims and shrinks a little, and
 * eases back when the finger lifts ([PressMotion]). The card's own coming
 * and going moves the whole layer ([CardMotion]), so only the cascade and
 * presses repaint, and only while they move.
 *
 * GL thread, except [show], [openFrom] and [leaveForApp].
 */
class LauncherPainter : CanvasLayer.Painter {
    /** What a tile without an app icon shows instead. */
    enum class Glyph { INITIAL, PHONE, CAR_SCREEN }

    data class Tile(
        val slot: LauncherTile,
        val label: String,
        val icon: Bitmap?,
        val current: Boolean,
        val glyph: Glyph = Glyph.INITIAL,
        /** Unread conversations, shown on the icon's corner when there are any. */
        val badge: Int = 0,
    )

    data class Frame(
        val layout: LauncherLayout,
        val tiles: List<Tile>,
        val pressed: Int?,
        val theme: CarTheme,
        /** When the launcher opened (`SystemClock.uptimeMillis()`), for the tiles' cascade. */
        val openedAt: Long,
        /** All the entries, shown or not, for the cascade's spacing. */
        val count: Int,
    )

    private val frame = AtomicReference<Frame?>(null)
    private val painted = AtomicReference<Frame?>(null)
    private val cardMotion = CardMotion(CardMotion.Style.SCALE)
    private val press = PressMotion<Int>()
    private var lastLayout: LauncherLayout? = null
    private val labels = HashMap<String, String>()

    private val cards = WidgetCards()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fade = Paint()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val path = Path()
    private val rect = RectF()

    /** What to draw; null puts it away. Any thread. */
    fun show(next: Frame?) {
        frame.set(next)
    }

    /** The next time the launcher opens, it grows out of [button]. Main thread, before [show]. */
    fun openFrom(button: PixelRect?) {
        cardMotion.openFrom(button)
    }

    /** The next time the launcher closes, it's because an app opened from it. Main thread, before [show]. */
    fun leaveForApp() {
        cardMotion.leaveForApp()
    }

    private fun sync(nowMs: Long) {
        cardMotion.sync(frame.get() != null, nowMs)
    }

    override fun needsPaint(): Boolean {
        val now = SystemClock.uptimeMillis()
        sync(now)
        // Going out: the pixels stay as they are while the layer fades.
        val next = frame.get() ?: return false
        return next != painted.get() || moving(next, now)
    }

    override fun lingering(nowMs: Long): Boolean {
        sync(nowMs)
        return frame.get() == null && cardMotion.running(nowMs)
    }

    override fun motion(nowMs: Long): CanvasLayer.LayerMotion {
        sync(nowMs)
        val l = frame.get()?.layout ?: lastLayout
        return cardMotion.motion(nowMs, l?.area, l?.unit ?: 1f)
    }

    /** The tiles are still coming in, or a press is still easing in or out. */
    private fun moving(f: Frame, nowMs: Long): Boolean =
        press.running(nowMs) || (!Motion.reduced && nowMs - f.openedAt < cascadeEnd(f))

    private fun cascadeEnd(f: Frame): Long = Motion.cascadeDelay(f.count - 1, f.count) + Motion.CASCADE_MS

    override fun paint(canvas: Canvas) {
        val f = frame.get()
        val now = SystemClock.uptimeMillis()
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        painted.set(f)
        if (f == null) return
        lastLayout = f.layout
        press.set(f.pressed, now)
        try {
            paintFrame(canvas, f, now)
        } catch (e: RuntimeException) {
            // An app's icon or name must not stop the video.
            Log.w("rustauto", "launcher paint failed", e)
        }
    }

    private fun paintFrame(canvas: Canvas, f: Frame, now: Long) {
        val l = f.layout
        val theme = f.theme
        val u = l.unit
        cards.draw(canvas, rectOf(l.area), 28f * u, theme, u)

        titlePaint.color = theme.onSurface
        titlePaint.textSize = 24f * u
        val title = l.title
        canvas.drawText("Apps", title.left.toFloat(), centreBaseline(title, titlePaint), titlePaint)

        canvas.save()
        canvas.clipRect(rectOf(l.grid))
        labelPaint.textSize = 15f * u
        val elapsed = now - f.openedAt
        for (t in f.tiles) drawTile(canvas, f, t, cascade(t.slot.index, f, elapsed), press.value(t.slot.index, now))
        canvas.restore()
        drawScrollEdges(canvas, l, theme)
    }

    /** How far tile [index] has come in, 0 to 1, [elapsed] ms after the launcher opened. */
    private fun cascade(index: Int, f: Frame, elapsed: Long): Float {
        if (Motion.reduced) return 1f
        val t = (elapsed - Motion.cascadeDelay(index, f.count)).toFloat() / Motion.CASCADE_MS
        return Motion.EMPHASIZED_DECELERATE.at(t.coerceIn(0f, 1f))
    }

    private fun drawTile(canvas: Canvas, f: Frame, t: Tile, appear: Float, pressed: Float) {
        if (appear <= 0f) return
        val s = t.slot
        val theme = f.theme
        val u = f.layout.unit
        val alpha = (appear * 255).roundToInt()
        canvas.save()
        // Coming in: rising into place and growing from 92%.
        canvas.translate(0f, (1f - appear) * Motion.APPEAR_SLIDE_DP * u)
        if (pressed > 0f) {
            fill.color = scaleAlpha(theme.pressed, pressed * appear)
            canvas.drawRoundRect(rectOf(s.rect), 20f * u, 20f * u, fill)
        }
        val cx = s.icon.left + s.icon.width / 2f
        val cy = s.icon.top + s.icon.height / 2f
        val radius = min(s.icon.width, s.icon.height) / 2f
        val grow = 0.92f + 0.08f * appear
        val shrink = 1f - (1f - Motion.PRESSED_SCALE) * pressed
        canvas.save()
        canvas.scale(grow * shrink, grow * shrink, cx, cy)
        val icon = t.icon
        if (icon != null) {
            bitmapPaint.alpha = alpha
            rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
            canvas.drawBitmap(icon, null, rect, bitmapPaint)
        } else {
            when (t.glyph) {
                Glyph.PHONE -> {
                    fill.color = scaleAlpha(PhoneIcon.GREEN, appear)
                    canvas.drawCircle(cx, cy, radius, fill)
                    glyphFill.color = scaleAlpha(Color.WHITE, appear)
                    PhoneIcon.CALL.draw(canvas, cx, cy, radius, glyphFill)
                }
                Glyph.CAR_SCREEN -> {
                    fill.color = scaleAlpha(theme.surfaceTonal, appear)
                    canvas.drawCircle(cx, cy, radius, fill)
                    drawExit(canvas, cx, cy, radius, scaleAlpha(theme.onSurface, appear))
                }
                Glyph.INITIAL -> {
                    fill.color = scaleAlpha(theme.surfaceTonal, appear)
                    canvas.drawCircle(cx, cy, radius, fill)
                    drawInitial(canvas, t.label, cx, cy, radius, scaleAlpha(theme.onSurface, appear))
                }
            }
        }
        if (t.current) {
            ring.color = scaleAlpha(theme.accent, appear)
            ring.strokeWidth = 3f * u
            canvas.drawCircle(cx, cy, radius + 5f * u, ring)
        }
        if (t.badge > 0) drawBadge(canvas, t.badge, cx, cy, radius, theme, u, appear)
        canvas.restore()
        labelPaint.color = scaleAlpha(theme.onSurface, appear)
        val width = s.label.width.toFloat()
        val text = labels.getOrPut("${t.label}|${s.label.width}|${labelPaint.textSize}") {
            if (labels.size > MAX_LABELS) labels.clear()
            TextUtils.ellipsize(t.label, labelPaint, width, TextUtils.TruncateAt.END).toString()
        }
        canvas.drawText(text, s.label.left + width / 2f, centreBaseline(s.label, labelPaint), labelPaint)
        canvas.restore()
    }

    /**
     * Over a scrolling grid: the tiles fade into the card at an edge with
     * more beyond it, and a thin bar at the right shows where the grid is.
     */
    private fun drawScrollEdges(canvas: Canvas, l: LauncherLayout, theme: CarTheme) {
        if (l.maxScroll <= 0) return
        val u = l.unit
        val g = l.grid
        val edge = 24f * u
        val solid = theme.surface
        val clear = solid and 0x00FFFFFF
        if (l.scroll > 0) {
            fade.shader = LinearGradient(0f, g.top.toFloat(), 0f, g.top + edge, solid, clear, Shader.TileMode.CLAMP)
            canvas.drawRect(g.left.toFloat(), g.top.toFloat(), g.right.toFloat(), g.top + edge, fade)
        }
        if (l.scroll < l.maxScroll) {
            fade.shader = LinearGradient(0f, g.bottom - edge, 0f, g.bottom.toFloat(), clear, solid, Shader.TileMode.CLAMP)
            canvas.drawRect(g.left.toFloat(), g.bottom - edge, g.right.toFloat(), g.bottom.toFloat(), fade)
        }
        fade.shader = null
        val track = g.height.toFloat()
        val thumb = max(track * g.height / max(1, l.contentHeight), 32f * u).coerceAtMost(track)
        val top = g.top + (track - thumb) * l.scroll / l.maxScroll
        val x = g.right + (l.area.right - g.right) / 2f
        fill.color = scaleAlpha(theme.onSurfaceVariant, 0.5f)
        rect.set(x - 2f * u, top, x + 2f * u, top + thumb)
        canvas.drawRoundRect(rect, 2f * u, 2f * u, fill)
    }

    /**
     * The rail's unread badge on the icon's top right corner, with a ring of
     * the card's colour so it stands off the icon.
     */
    private fun drawBadge(canvas: Canvas, count: Int, cx: Float, cy: Float, radius: Float, theme: CarTheme, u: Float, appear: Float) {
        val label = if (count > 9) "9+" else count.toString()
        badgePaint.textSize = 14f * u
        val height = 24f * u
        val width = max(height, badgePaint.measureText(label) + 12f * u)
        // Its centre on the circle, at 45 degrees.
        val bx = cx + radius * 0.71f
        val by = cy - radius * 0.71f
        val edge = 2.5f * u
        rect.set(bx - width / 2f - edge, by - height / 2f - edge, bx + width / 2f + edge, by + height / 2f + edge)
        fill.color = scaleAlpha(theme.surface or (0xFF shl 24), appear)
        canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, fill)
        rect.inset(edge, edge)
        fill.color = scaleAlpha(theme.error, appear)
        canvas.drawRoundRect(rect, height / 2f, height / 2f, fill)
        badgePaint.color = scaleAlpha(theme.onError, appear)
        canvas.drawText(label, bx, by - (badgePaint.ascent() + badgePaint.descent()) / 2f, badgePaint)
    }

    private fun drawInitial(canvas: Canvas, label: String, cx: Float, cy: Float, radius: Float, color: Int) {
        val initial = label.firstOrNull()?.uppercase() ?: return
        val old = labelPaint.textSize
        labelPaint.textSize = radius
        labelPaint.color = color
        canvas.drawText(initial, cx, cy - (labelPaint.ascent() + labelPaint.descent()) / 2f, labelPaint)
        labelPaint.textSize = old
    }

    /** A door with an arrow leaving it, in a [radius] circle. */
    private fun drawExit(canvas: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        val s = radius / 12f
        glyph.color = color
        glyph.strokeWidth = (2f * s).coerceAtLeast(1f)
        fun x(v: Float) = cx + (v - 12f) * s
        fun y(v: Float) = cy + (v - 12f) * s
        path.rewind()
        path.moveTo(x(10f), y(4f)); path.lineTo(x(5f), y(4f)); path.lineTo(x(5f), y(20f)); path.lineTo(x(10f), y(20f))
        path.moveTo(x(15f), y(8f)); path.lineTo(x(19f), y(12f)); path.lineTo(x(15f), y(16f))
        path.moveTo(x(19f), y(12f)); path.lineTo(x(9f), y(12f))
        canvas.drawPath(path, glyph)
    }

    private fun centreBaseline(r: PixelRect, paint: Paint): Float = r.top + r.height / 2f - (paint.ascent() + paint.descent()) / 2f

    private fun rectOf(r: PixelRect) = RectF(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())

    /** [color] with its alpha multiplied by [by] (0 to 1). */
    private fun scaleAlpha(color: Int, by: Float): Int {
        val a = ((color ushr 24) * by.coerceIn(0f, 1f)).roundToInt()
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    private companion object {
        const val MAX_LABELS = 256
    }
}
