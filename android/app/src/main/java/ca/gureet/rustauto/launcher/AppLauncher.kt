package ca.gureet.rustauto.launcher

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import ca.gureet.rustauto.carhost.CarApps
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.dashboard.TouchMapping
import ca.gureet.rustauto.media.MediaApps
import ca.gureet.rustauto.theme.AppIcons
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.WidgetCards
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * The app launcher: a grid of the phone's car apps (navigation apps first)
 * and media apps, and the car's own screen, opened from the rail's apps
 * button. Picking a car app switches the session's map to it, picking a
 * media app opens it on the media screen ([onPick] does either).
 *
 * Main thread only; [LauncherPainter] paints it on the GL thread.
 */
class AppLauncher(
    private val context: Context,
    private val painter: LauncherPainter,
    private val onPick: (LauncherEntry) -> Unit,
) {
    private val icons = AppIcons(context)
    private var entries: List<LauncherEntry> = emptyList()
    private var area: PixelRect? = null
    private var density = 1f
    private var uiScale = 1f
    private var pressed: Int? = null

    /** The car app showing now, and the media app last used: drawn with a ring. */
    private var currentCarApp: ComponentName? = null
    private var currentMedia: String? = null

    var layout: LauncherLayout? = null
        private set

    var isOpen = false
        private set

    var theme: CarTheme = CarTheme.NIGHT

    /** Opens the grid; reads the package manager for the apps installed now. */
    fun open(carApp: ComponentName, mediaApp: String?) {
        isOpen = true
        currentCarApp = carApp
        currentMedia = mediaApp
        val car = CarApps.installed(context).map { LauncherEntry.CarApp(it.component, it.label) }
        val media = MediaApps.find(context).map { LauncherEntry.MediaApp(it.packageName, it.label) }
        entries = car + media + LauncherEntry.CarScreen(CAR_SCREEN_LABEL)
        pressed = null
        Log.i(TAG, "launcher: open, ${car.size} car apps, ${media.size} media apps")
        relayout()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        pressed = null
        layout = null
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

    /** Whether a finger landing at ([x], [y]) is the launcher's: anywhere on it while it's open. */
    fun press(x: Int, y: Int): Boolean {
        if (!isOpen) return false
        pressed = layout?.hitTest(x, y)
        render()
        return true
    }

    /** A finger's move or release, in visible-area pixels. A tap is a release on the tile it pressed. */
    fun onTouch(action: Int, x: Int, y: Int) {
        val current = layout ?: return
        when (action) {
            TouchMapping.ACTION_RELEASE -> {
                val tapped = pressed?.takeIf { current.hitTest(x, y) == it }
                pressed = null
                render()
                tapped?.let { entries.getOrNull(it) }?.let { entry ->
                    Log.i(TAG, "launcher: picked ${entry.label}")
                    onPick(entry)
                }
            }
            TouchMapping.ACTION_DRAG -> if (pressed != null && current.hitTest(x, y) != pressed) {
                pressed = null
                render()
            }
        }
    }

    fun cancel() {
        if (pressed == null) return
        pressed = null
        render()
    }

    private fun relayout() {
        val a = area ?: return
        if (!isOpen) return
        layout = LauncherLayout.compute(a, density, uiScale, entries.size)
        render()
    }

    /** Hands the painter what to draw now. */
    fun render() {
        val l = layout ?: return
        if (!isOpen) return
        val iconSize = l.tiles.firstOrNull()?.icon?.width ?: 0
        val tiles = l.tiles.mapNotNull { tile ->
            val entry = entries.getOrNull(tile.index) ?: return@mapNotNull null
            val (icon, current) = when (entry) {
                is LauncherEntry.CarApp -> icons.circle(entry.component.packageName, iconSize) to (entry.component == currentCarApp)
                is LauncherEntry.MediaApp -> icons.circle(entry.packageName, iconSize) to (entry.packageName == currentMedia)
                is LauncherEntry.CarScreen -> null to false
            }
            LauncherPainter.Tile(tile, entry.label, icon, current, entry is LauncherEntry.CarScreen)
        }
        painter.show(LauncherPainter.Frame(l, tiles, pressed, theme))
    }

    private companion object {
        const val TAG = "rustauto"
        const val CAR_SCREEN_LABEL = "Car screen"
    }
}

/** Paints the [AppLauncher]'s card and tiles, only when they change. */
class LauncherPainter : CanvasLayer.Painter {
    data class Tile(
        val slot: LauncherTile,
        val label: String,
        val icon: Bitmap?,
        val current: Boolean,
        val carScreen: Boolean,
    )

    data class Frame(val layout: LauncherLayout, val tiles: List<Tile>, val pressed: Int?, val theme: CarTheme)

    private val frame = AtomicReference<Frame?>(null)
    private val painted = AtomicReference<Frame?>(null)
    private var cleared = true
    private val cards = WidgetCards()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /** What to draw; null hides it. Any thread. */
    fun show(next: Frame?) {
        frame.set(next)
    }

    override fun needsPaint(): Boolean {
        val f = frame.get()
        return if (f == null) !cleared else f != painted.get()
    }

    override fun paint(canvas: Canvas) {
        val f = frame.get()
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        painted.set(f)
        cleared = f == null
        if (f == null) return
        val l = f.layout
        val theme = f.theme
        val u = l.unit
        val card = RectF(l.area.left.toFloat(), l.area.top.toFloat(), l.area.right.toFloat(), l.area.bottom.toFloat())
        cards.draw(canvas, card, 28f * u, theme, u)

        titlePaint.color = theme.onSurface
        titlePaint.textSize = 24f * u
        val title = l.title
        canvas.drawText("Apps", title.left.toFloat(), title.top + title.height / 2f - (titlePaint.ascent() + titlePaint.descent()) / 2f, titlePaint)

        labelPaint.textSize = 15f * u
        for (t in f.tiles) {
            val s = t.slot
            if (f.pressed == s.index) {
                fill.color = theme.pressed
                val r = RectF(s.rect.left.toFloat(), s.rect.top.toFloat(), s.rect.right.toFloat(), s.rect.bottom.toFloat())
                canvas.drawRoundRect(r, 20f * u, 20f * u, fill)
            }
            val cx = s.icon.left + s.icon.width / 2f
            val cy = s.icon.top + s.icon.height / 2f
            val radius = min(s.icon.width, s.icon.height) / 2f
            when {
                t.icon != null -> canvas.drawBitmap(t.icon, null, RectF(cx - radius, cy - radius, cx + radius, cy + radius), bitmapPaint)
                else -> {
                    fill.color = theme.surfaceTonal
                    canvas.drawCircle(cx, cy, radius, fill)
                    if (t.carScreen) drawExit(canvas, cx, cy, radius, theme.onSurface) else drawInitial(canvas, t.label, cx, cy, radius, theme)
                }
            }
            if (t.current) {
                ring.color = theme.accent
                ring.strokeWidth = 3f * u
                canvas.drawCircle(cx, cy, radius + 4f * u, ring)
            }
            labelPaint.color = theme.onSurface
            val text = TextUtils.ellipsize(t.label, labelPaint, s.label.width.toFloat(), TextUtils.TruncateAt.END).toString()
            val baseline = s.label.top + s.label.height / 2f - (labelPaint.ascent() + labelPaint.descent()) / 2f
            canvas.drawText(text, s.label.left + s.label.width / 2f, baseline, labelPaint)
        }
    }

    private fun drawInitial(canvas: Canvas, label: String, cx: Float, cy: Float, radius: Float, theme: CarTheme) {
        val initial = label.firstOrNull()?.uppercase() ?: return
        val old = labelPaint.textSize
        labelPaint.textSize = radius
        labelPaint.color = theme.onSurface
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
        val path = android.graphics.Path().apply {
            moveTo(x(10f), y(4f)); lineTo(x(5f), y(4f)); lineTo(x(5f), y(20f)); lineTo(x(10f), y(20f))
            moveTo(x(15f), y(8f)); lineTo(x(19f), y(12f)); lineTo(x(15f), y(16f))
            moveTo(x(19f), y(12f)); lineTo(x(9f), y(12f))
        }
        canvas.drawPath(path, glyph)
    }
}
