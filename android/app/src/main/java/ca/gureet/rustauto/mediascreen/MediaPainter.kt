package ca.gureet.rustauto.mediascreen

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import androidx.core.graphics.PathParser
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.media.PlaybackPosition
import ca.gureet.rustauto.template.Key
import ca.gureet.rustauto.template.TextMeasure
import ca.gureet.rustauto.theme.ArtBackdrop
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.CardMotion
import ca.gureet.rustauto.theme.WidgetCards
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

/** Everything the media screen shows at one moment. */
data class MediaFrame(
    val model: MediaModel,
    val layout: MediaLayout,
    /** What's under the driver's finger. */
    val pressed: MediaTarget?,
    /** Where the track is, in whole seconds, so Now Playing repaints once a second at most. */
    val positionMs: Long,
    /** Goes up as art finishes loading, so the frame is painted again. */
    val artVersion: Int,
    /** Day or night colours, the same as the dashboard's. */
    val theme: CarTheme = CarTheme.NIGHT,
)

/**
 * Paints the media screen ([MediaFrame]) as one widget card over the map,
 * beside rustauto's rail: the header, tabs, lists and grids with the app's
 * art, the Now Playing view, messages and the keyboard. Browsing is on the
 * theme's surface, day or night; Now Playing sits on the track's blurred,
 * dimmed art like the dashboard's music widgets, with white words and the
 * accent Play/Pause.
 *
 * Painted on the compositor's GL thread, only when the frame changes.
 */
class MediaPainter : CanvasLayer.Painter {
    private val frame = AtomicReference<MediaFrame?>(null)
    private val painted = AtomicReference<MediaFrame?>(null)

    /** Looks up loaded art; set by [MediaScreen]. Read on the GL thread. */
    @Volatile
    var art: (ArtKey?) -> Bitmap? = { null }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val rect = RectF()
    private val medium = Typeface.create(Typeface.DEFAULT, 500, false)
    private val semibold = Typeface.create(Typeface.DEFAULT, 600, false)
    private val cards = WidgetCards()
    private val backdrop = ArtBackdrop()

    /** The colours of what's being painted: the theme's, or the music's on its art. */
    private var c: Ink = Ink.of(CarTheme.NIGHT)

    // Used by the layout on the main thread, separate from the painting paints.
    private val measurePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = medium }

    /** Measures text the way the painter draws it. Main thread. */
    val measure = TextMeasure { value, size ->
        synchronized(measurePaint) {
            measurePaint.textSize = size
            measurePaint.measureText(value)
        }
    }

    private var paints = 0
    private var slowestNanos = 0L

    /** Sets what to paint next, or null for nothing. Any thread. */
    fun show(next: MediaFrame?) {
        frame.set(next)
    }

    /**
     * Opening fades the screen in and slides it up (or grows it out of the
     * launcher tile that opened it); closing fades it out and down with the
     * last frame still in the buffer. Both move the whole layer on the GPU,
     * so nothing is repainted for them. GL thread, except [openFrom].
     */
    private val cardMotion = CardMotion(CardMotion.Style.SLIDE)

    /** The layout last painted, for the size of the slide once the frame is gone. */
    private var lastLayout: MediaLayout? = null

    /** The next time the screen opens, it grows out of [tile] (a launcher tile's icon). Main thread, before [show]. */
    fun openFrom(tile: PixelRect?) {
        cardMotion.openFrom(tile)
    }

    private fun sync(nowMs: Long) {
        cardMotion.sync(frame.get() != null, nowMs)
    }

    override fun needsPaint(): Boolean {
        val next = frame.get()
        // Keep the closing screen's pixels until it has faded out.
        if (next == null && cardMotion.running(SystemClock.uptimeMillis())) return false
        return painted.get() != next
    }

    override fun lingering(nowMs: Long): Boolean {
        sync(nowMs)
        return frame.get() == null && cardMotion.running(nowMs)
    }

    override fun motion(nowMs: Long): CanvasLayer.LayerMotion {
        sync(nowMs)
        val l = frame.get()?.layout ?: lastLayout
        return cardMotion.motion(nowMs, l?.area, l?.px(1f) ?: 1f)
    }

    override fun paint(canvas: Canvas) {
        val current = frame.get()
        val start = SystemClock.elapsedRealtimeNanos()
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (current != null) {
            lastLayout = current.layout
            try {
                paintFrame(canvas, current)
            } catch (e: RuntimeException) {
                // A bad image or text from the app must not stop the video.
                Log.w(TAG, "media screen paint failed", e)
            }
        }
        painted.set(current)
        val nanos = SystemClock.elapsedRealtimeNanos() - start
        slowestNanos = max(slowestNanos, nanos)
        if (++paints % PAINTS_PER_LOG == 0) {
            Log.i(TAG, "media screen: $PAINTS_PER_LOG paints, slowest ${"%.1f".format(slowestNanos / 1_000_000f)} ms")
            slowestNanos = 0L
        }
    }

    private fun paintFrame(canvas: Canvas, f: MediaFrame) {
        val l = f.layout
        val card = rectOf(l.area)
        val corner = l.px(CORNER_DP)
        val unit = l.px(1f)
        val playing = f.model.playback
        if (l.playback != null && playing != null) {
            // Now Playing on the track's blurred art, as the music widgets.
            c = Ink.MUSIC
            cards.shadow(canvas, card, corner, f.theme, unit)
            backdrop.draw(canvas, art(playing.art), card, corner)
        } else {
            c = Ink.of(f.theme)
            cards.draw(canvas, card, corner, f.theme, unit)
        }
        drawHeader(canvas, f)
        l.tabRow?.let { row ->
            fill.color = c.divider
            canvas.drawRect(row.left.toFloat(), row.bottom - l.px(1f), row.right.toFloat(), row.bottom.toFloat(), fill)
        }
        for (slot in l.tabs) drawTab(canvas, f, slot)
        l.content?.let { drawCells(canvas, f, it) }
        l.playback?.let { drawPlayback(canvas, f, it) }
        l.message?.let { drawMessage(canvas, f, it) }
        l.keyboard?.let { drawKeyboard(canvas, f, it) }
    }

    private fun drawHeader(canvas: Canvas, f: MediaFrame) {
        val l = f.layout
        val m = f.model
        fill.color = c.divider
        canvas.drawRect(l.header.left.toFloat(), l.header.bottom - l.px(1f), l.header.right.toFloat(), l.header.bottom.toFloat(), fill)

        for (button in l.headerButtons) {
            if (button.target == MediaTarget.Apps) continue
            val glyph = when (button.target) {
                MediaTarget.Back -> Glyph.BACK
                MediaTarget.Search -> Glyph.SEARCH
                MediaTarget.NowPlaying -> Glyph.EQUALIZER
                MediaTarget.Browse -> Glyph.BROWSE
                MediaTarget.Queue -> Glyph.QUEUE
                else -> continue
            }
            val r = rectOf(button.rect)
            val radius = min(r.width(), r.height()) / 2f
            if (button.target != MediaTarget.Back) {
                fill.color = c.tonal
                canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
            }
            if (f.pressed == button.target) {
                fill.color = c.pressed
                canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
            }
            drawGlyph(canvas, glyph, r.centerX(), r.centerY(), l.px(24f), c.on)
        }

        l.chip?.let { chip ->
            val r = rectOf(chip)
            val switchable = m.apps.size > 1
            val radius = r.height() / 2f
            if (switchable) {
                fill.color = c.tonal
                canvas.drawRoundRect(r, radius, radius, fill)
                if (f.pressed == MediaTarget.Apps) {
                    fill.color = c.pressed
                    canvas.drawRoundRect(r, radius, radius, fill)
                }
            }
            val iconSize = l.px(MediaLayout.CHIP_ICON_DP)
            val iconLeft = r.left + l.px(12f)
            drawArt(canvas, m.app?.icon, RectF(iconLeft, r.centerY() - iconSize / 2f, iconLeft + iconSize, r.centerY() + iconSize / 2f), l.px(8f), Glyph.MUSIC, contain = true)
            val textLeft = iconLeft + iconSize + l.px(12f)
            val chevron = if (switchable) l.px(MediaLayout.CHEVRON_DP) + l.px(4f) else 0f
            text.typeface = medium
            text.textSize = l.px(MediaLayout.HEADER_TEXT_DP)
            text.color = c.on
            drawLine(canvas, m.app?.label.orEmpty(), textLeft, r.right - l.px(14f) - chevron, r.top, r.height(), center = false)
            if (switchable) {
                drawGlyph(canvas, Glyph.CHEVRON_DOWN, r.right - l.px(14f) - l.px(MediaLayout.CHEVRON_DP) / 2f, r.centerY(), l.px(MediaLayout.CHEVRON_DP), c.variant)
            }
        }

        val title = l.title
        val titleText = l.titleText
        if (title != null && titleText != null) {
            text.typeface = medium
            text.textSize = l.px(MediaLayout.HEADER_TEXT_DP)
            text.color = c.on
            drawLine(canvas, titleText, title.left.toFloat(), title.right.toFloat(), title.top.toFloat(), title.height.toFloat(), center = false)
        }

        l.searchBox?.let { box ->
            val r = rectOf(box)
            val radius = r.height() / 2f
            fill.color = c.tonal
            canvas.drawRoundRect(r, radius, radius, fill)
            if (f.pressed == MediaTarget.SearchBox) {
                fill.color = c.pressed
                canvas.drawRoundRect(r, radius, radius, fill)
            }
            val glyph = l.px(22f)
            drawGlyph(canvas, Glyph.SEARCH, r.left + l.px(14f) + glyph / 2f, r.centerY(), glyph, c.variant)
            val left = r.left + l.px(14f) + glyph + l.px(10f)
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(18f)
            if (m.query.isEmpty()) {
                text.color = c.variant
                drawLine(canvas, "Search ${m.app?.label.orEmpty()}".trim(), left, r.right - l.px(16f), r.top, r.height(), center = false)
            } else {
                text.color = c.on
                drawLine(canvas, m.query, left, r.right - l.px(20f), r.top, r.height(), center = false)
            }
            if (m.keyboard) {
                // A caret after the text.
                val shown = min(text.measureText(m.query), r.right - l.px(20f) - left)
                fill.color = c.on
                canvas.drawRect(left + shown + l.px(2f), r.top + r.height() * 0.28f, left + shown + l.px(4f), r.bottom - r.height() * 0.28f, fill)
            }
        }
    }

    private fun drawTab(canvas: Canvas, f: MediaFrame, slot: TabSlot) {
        val l = f.layout
        val tab = f.model.tabs.getOrNull(slot.index) ?: return
        val selected = slot.index == f.model.tab
        val r = rectOf(slot.rect)
        val radius = r.height() / 2f
        if (selected) {
            fill.color = c.tonal
            canvas.drawRoundRect(r, radius, radius, fill)
        }
        if (f.pressed == MediaTarget.Tab(slot.index)) {
            fill.color = c.pressed
            canvas.drawRoundRect(r, radius, radius, fill)
        }
        val colour = if (selected) c.on else c.variant
        text.typeface = medium
        text.textSize = l.px(MediaLayout.TAB_TEXT_DP)
        text.color = colour
        val pad = l.px(MediaLayout.TAB_PADDING_DP)
        val iconSize = l.px(MediaLayout.TAB_ICON_DP)
        val bitmap = if (slot.icon) art(tab.icon) else null
        if (bitmap == null) {
            drawLine(canvas, tab.title, r.left + l.px(8f), r.right - l.px(8f), r.top, r.height(), center = true)
            return
        }
        // Icon and title centred together.
        val room = r.width() - 2 * pad - iconSize - l.px(8f)
        val shown = TextUtils.ellipsize(tab.title, text, room, TextUtils.TruncateAt.END).toString()
        val total = iconSize + l.px(8f) + text.measureText(shown)
        val left = r.centerX() - total / 2f
        drawTinted(canvas, bitmap, RectF(left, r.centerY() - iconSize / 2f, left + iconSize, r.centerY() + iconSize / 2f), colour)
        canvas.drawText(shown, left + iconSize + l.px(8f), baseline(r.top, r.height()), text)
    }

    private fun drawCells(canvas: Canvas, f: MediaFrame, area: PixelRect) {
        val l = f.layout
        canvas.save()
        canvas.clipRect(rectOf(area))
        for ((i, cell) in l.cells.withIndex()) {
            when (cell.kind) {
                CellKind.GROUP -> drawGroup(canvas, l, cell)
                CellKind.ROW -> drawRow(canvas, f, cell, divider = l.cells.getOrNull(i + 1)?.kind == CellKind.ROW)
                CellKind.TILE -> drawTile(canvas, f, cell)
                CellKind.QUEUE_ROW -> drawQueueRow(canvas, f, cell)
                CellKind.APP_TILE -> drawAppTile(canvas, f, cell)
            }
        }
        canvas.restore()
        if (l.maxScroll > 0) {
            // A thin scrollbar on the right.
            val track = area.height - l.px(16f)
            val total = area.height + l.maxScroll
            val thumb = max(l.px(32f), track * area.height / total.toFloat())
            val top = area.top + l.px(8f) + (track - thumb) * l.scroll / l.maxScroll.toFloat()
            val x = area.right - l.px(6f)
            fill.color = (c.variant and 0x00FFFFFF) or 0x73000000
            rect.set(x - l.px(3f), top, x, top + thumb)
            canvas.drawRoundRect(rect, l.px(2f), l.px(2f), fill)
        }
    }

    private fun drawGroup(canvas: Canvas, l: MediaLayout, cell: MediaCell) {
        text.typeface = medium
        text.textSize = l.px(MediaLayout.GROUP_TEXT_DP)
        text.color = c.variant
        val r = rectOf(cell.rect)
        drawLine(canvas, cell.title, r.left + l.px(8f), r.right, r.top + l.px(8f), r.height() - l.px(8f), center = false)
    }

    private fun drawRow(canvas: Canvas, f: MediaFrame, cell: MediaCell, divider: Boolean) {
        val l = f.layout
        val item = cell.item ?: return
        val r = rectOf(cell.rect)
        if (f.pressed == cell.target) {
            fill.color = c.tonal
            canvas.drawRoundRect(r, l.px(16f), l.px(16f), fill)
        }
        val pad = l.px(8f)
        var left = r.left + pad
        if (item.style.category) {
            val size = l.px(MediaLayout.CATEGORY_ICON_DP)
            val bitmap = art(item.art)
            if (bitmap != null) {
                drawTinted(canvas, bitmap, RectF(left, r.centerY() - size / 2f, left + size, r.centerY() + size / 2f), c.on)
                left += size + l.px(16f)
            }
        } else {
            val size = l.px(MediaLayout.ROW_ART_DP)
            drawArt(canvas, item.art, RectF(left, r.centerY() - size / 2f, left + size, r.centerY() + size / 2f), l.px(6f), if (item.browsable) Glyph.FOLDER else Glyph.MUSIC)
            left += size + l.px(16f)
        }

        // Trailing: chevron for folders, then what's playing, downloaded, played.
        var right = r.right - pad
        val glyph = l.px(22f)
        if (item.browsable) {
            drawGlyph(canvas, Glyph.CHEVRON, right - glyph / 2f, r.centerY(), glyph, c.variant)
            right -= glyph + l.px(8f)
        }
        if (cell.current) {
            drawGlyph(canvas, Glyph.EQUALIZER, right - glyph / 2f, r.centerY(), glyph, c.on)
            right -= glyph + l.px(8f)
        }
        if (item.downloaded) {
            drawGlyph(canvas, Glyph.DOWNLOADED, right - glyph / 2f, r.centerY(), l.px(20f), c.variant)
            right -= glyph + l.px(8f)
        }
        if (item.played) {
            drawGlyph(canvas, Glyph.CHECK, right - glyph / 2f, r.centerY(), l.px(20f), c.variant)
            right -= glyph + l.px(8f)
        }

        val titleLine = l.px(24f)
        val subtitleLine = if (cell.subtitle.isNotEmpty() || item.explicit) l.px(20f) else 0f
        val progressLine = if (item.progress != null && !item.played) l.px(10f) else 0f
        val top = r.top + (r.height() - titleLine - subtitleLine - progressLine) / 2f
        text.typeface = if (cell.current) semibold else medium
        text.textSize = l.px(MediaLayout.ROW_TITLE_DP)
        text.color = c.on
        drawLine(canvas, cell.title, left, right, top, titleLine, center = false)
        if (subtitleLine > 0f) {
            var textLeft = left
            if (item.explicit) textLeft += drawExplicit(canvas, l, textLeft, top + titleLine, subtitleLine)
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(MediaLayout.ROW_TEXT_DP)
            text.color = c.variant
            drawLine(canvas, cell.subtitle, textLeft, right, top + titleLine, subtitleLine, center = false)
        }
        item.progress?.takeIf { !item.played }?.let { progress ->
            val y = top + titleLine + subtitleLine + l.px(4f)
            val width = min(right - left, l.px(160f))
            fill.color = c.track
            rect.set(left, y, left + width, y + l.px(3f))
            canvas.drawRoundRect(rect, l.px(2f), l.px(2f), fill)
            fill.color = c.on
            rect.right = left + width * progress.coerceIn(0f, 1f)
            canvas.drawRoundRect(rect, l.px(2f), l.px(2f), fill)
        }
        if (divider) {
            fill.color = c.divider
            canvas.drawRect(left, r.bottom - l.px(1f), r.right - pad, r.bottom, fill)
        }
    }

    /** The "E" badge for explicit items; returns the width it took. */
    private fun drawExplicit(canvas: Canvas, l: MediaLayout, left: Float, top: Float, height: Float): Float {
        val size = l.px(16f)
        val y = top + (height - size) / 2f
        fill.color = c.variant
        rect.set(left, y, left + size, y + size)
        canvas.drawRoundRect(rect, l.px(3f), l.px(3f), fill)
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = l.px(11f)
        text.color = c.under
        drawLine(canvas, "E", left, left + size, y, size, center = true)
        return size + l.px(6f)
    }

    private fun drawTile(canvas: Canvas, f: MediaFrame, cell: MediaCell) {
        val l = f.layout
        val item = cell.item ?: return
        val r = rectOf(cell.rect)
        if (item.style.category) {
            val corner = l.px(20f)
            fill.color = c.tonal
            canvas.drawRoundRect(r, corner, corner, fill)
            if (f.pressed == cell.target) {
                fill.color = c.pressed
                canvas.drawRoundRect(r, corner, corner, fill)
            }
            val size = l.px(32f)
            val bitmap = art(item.art)
            val textTop = if (bitmap != null) {
                drawTinted(canvas, bitmap, RectF(r.centerX() - size / 2f, r.top + l.px(14f), r.centerX() + size / 2f, r.top + l.px(14f) + size), c.on)
                r.top + l.px(14f) + size + l.px(6f)
            } else {
                r.top
            }
            text.typeface = medium
            text.textSize = l.px(15f)
            text.color = c.on
            drawLine(canvas, cell.title, r.left + l.px(10f), r.right - l.px(10f), textTop, r.bottom - textTop - l.px(8f), center = true)
            return
        }
        val artRect = RectF(r.left, r.top, r.right, r.top + r.width())
        val artCorner = l.px(16f)
        drawArt(canvas, item.art, artRect, artCorner, if (item.browsable) Glyph.FOLDER else Glyph.MUSIC)
        if (f.pressed == cell.target) {
            fill.color = PRESSED_ON_ART
            canvas.drawRoundRect(artRect, artCorner, artCorner, fill)
        }
        if (cell.current) {
            // What's playing: the Play/Pause colours, as on the dashboard.
            val badge = l.px(32f)
            fill.color = CarTheme.MUSIC_PLAY
            canvas.drawCircle(artRect.right - badge * 0.75f, artRect.bottom - badge * 0.75f, badge / 2f, fill)
            drawGlyph(canvas, Glyph.EQUALIZER, artRect.right - badge * 0.75f, artRect.bottom - badge * 0.75f, l.px(20f), CarTheme.ON_MUSIC_PLAY)
        }
        val top = artRect.bottom + l.px(6f)
        text.typeface = if (cell.current) semibold else medium
        text.textSize = l.px(15f)
        text.color = c.on
        drawLine(canvas, cell.title, r.left + l.px(2f), r.right - l.px(2f), top, l.px(22f), center = false)
        if (cell.subtitle.isNotEmpty()) {
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(13f)
            text.color = c.variant
            drawLine(canvas, cell.subtitle, r.left + l.px(2f), r.right - l.px(2f), top + l.px(22f), l.px(18f), center = false)
        }
    }

    private fun drawQueueRow(canvas: Canvas, f: MediaFrame, cell: MediaCell) {
        val l = f.layout
        val r = rectOf(cell.rect)
        if (cell.current) {
            fill.color = c.tonal
            canvas.drawRoundRect(r, l.px(16f), l.px(16f), fill)
        }
        if (f.pressed == cell.target) {
            fill.color = if (cell.current) c.pressed else c.tonal
            canvas.drawRoundRect(r, l.px(16f), l.px(16f), fill)
        }
        val pad = l.px(8f)
        val size = l.px(MediaLayout.QUEUE_ART_DP)
        drawArt(canvas, cell.art, RectF(r.left + pad, r.centerY() - size / 2f, r.left + pad + size, r.centerY() + size / 2f), l.px(6f), Glyph.MUSIC)
        val left = r.left + pad + size + l.px(14f)
        var right = r.right - pad
        if (cell.current) {
            val glyph = l.px(22f)
            drawGlyph(canvas, Glyph.EQUALIZER, right - glyph / 2f, r.centerY(), glyph, c.on)
            right -= glyph + l.px(8f)
        }
        val titleLine = l.px(22f)
        val subtitleLine = if (cell.subtitle.isNotEmpty()) l.px(20f) else 0f
        val top = r.top + (r.height() - titleLine - subtitleLine) / 2f
        text.typeface = if (cell.current) semibold else medium
        text.textSize = l.px(17f)
        text.color = c.on
        drawLine(canvas, cell.title, left, right, top, titleLine, center = false)
        if (subtitleLine > 0f) {
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(14f)
            text.color = c.variant
            drawLine(canvas, cell.subtitle, left, right, top + titleLine, subtitleLine, center = false)
        }
    }

    private fun drawAppTile(canvas: Canvas, f: MediaFrame, cell: MediaCell) {
        val l = f.layout
        val r = rectOf(cell.rect)
        val corner = l.px(20f)
        fill.color = c.tonal
        canvas.drawRoundRect(r, corner, corner, fill)
        if (cell.current) {
            // The app playing now: outlined.
            stroke.color = c.on
            stroke.strokeWidth = l.px(2f)
            val half = stroke.strokeWidth / 2f
            canvas.drawRoundRect(r.left + half, r.top + half, r.right - half, r.bottom - half, corner - half, corner - half, stroke)
        }
        if (f.pressed == cell.target) {
            fill.color = c.pressed
            canvas.drawRoundRect(r, corner, corner, fill)
        }
        val size = l.px(MediaLayout.APP_ICON_DP)
        val top = r.top + l.px(16f)
        drawArt(canvas, cell.art, RectF(r.centerX() - size / 2f, top, r.centerX() + size / 2f, top + size), l.px(14f), Glyph.MUSIC, contain = true)
        text.typeface = medium
        text.textSize = l.px(15f)
        text.color = c.on
        drawLine(canvas, cell.title, r.left + l.px(8f), r.right - l.px(8f), top + size + l.px(8f), l.px(24f), center = true)
    }

    private fun drawPlayback(canvas: Canvas, f: MediaFrame, slots: PlaybackSlots) {
        val l = f.layout
        val info = f.model.playback ?: return
        slots.art?.let { a ->
            val artRect = rectOf(a)
            val artCorner = l.px(24f)
            cards.shadow(canvas, artRect, artCorner, f.theme, l.px(1f))
            drawArt(canvas, info.art, artRect, artCorner, Glyph.MUSIC)
        }

        text.typeface = semibold
        text.textSize = l.px(MediaLayout.TITLE_TEXT_DP)
        text.color = c.on
        drawLine(canvas, info.title.ifEmpty { f.model.app?.label.orEmpty() }, slots.title.left.toFloat(), slots.title.right.toFloat(), slots.title.top.toFloat(), slots.title.height.toFloat(), center = false)
        text.typeface = Typeface.DEFAULT
        text.textSize = l.px(MediaLayout.SUBTITLE_TEXT_DP)
        text.color = c.variant
        drawLine(canvas, info.subtitle, slots.subtitle.left.toFloat(), slots.subtitle.right.toFloat(), slots.subtitle.top.toFloat(), slots.subtitle.height.toFloat(), center = false)
        slots.album?.let { album ->
            text.textSize = l.px(MediaLayout.ALBUM_TEXT_DP)
            text.color = c.variant
            drawLine(canvas, info.album, album.left.toFloat(), album.right.toFloat(), album.top.toFloat(), album.height.toFloat(), center = false)
        }

        drawProgress(canvas, l, info, f.positionMs, slots.progress, f.pressed == MediaTarget.Seek)

        for (button in slots.controls) {
            val r = rectOf(button.rect)
            val radius = min(r.width(), r.height()) / 2f
            val pressed = f.pressed == button.target
            when (val target = button.target) {
                MediaTarget.PlayPause -> {
                    fill.color = c.play
                    canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
                    if (pressed) {
                        fill.color = (c.onPlay and 0x00FFFFFF) or 0x1F000000
                        canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
                    }
                    val glyph = if (info.playing || info.buffering) Glyph.PAUSE else Glyph.PLAY
                    drawGlyph(canvas, glyph, r.centerX(), r.centerY(), l.px(36f), c.onPlay)
                }
                MediaTarget.Previous, MediaTarget.Next -> {
                    // Like the dashboard's skip buttons: no background, a round highlight when pressed.
                    val enabled = if (target == MediaTarget.Previous) info.canPrevious else info.canNext
                    if (pressed) {
                        fill.color = c.pressed
                        canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
                    }
                    val glyph = if (target == MediaTarget.Previous) Glyph.PREVIOUS else Glyph.NEXT
                    drawGlyph(canvas, glyph, r.centerX(), r.centerY(), l.px(32f), c.on, if (enabled) 255 else DISABLED_ALPHA)
                }
                is MediaTarget.Custom -> {
                    if (pressed) {
                        fill.color = c.pressed
                        canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
                    }
                    val control = info.custom.firstOrNull { it.action == target.action }
                    val bitmap = art(control?.icon)
                    val size = l.px(26f)
                    if (bitmap != null) {
                        drawTinted(canvas, bitmap, RectF(r.centerX() - size / 2f, r.centerY() - size / 2f, r.centerX() + size / 2f, r.centerY() + size / 2f), c.on)
                    } else {
                        // No icon: the first letter of its name.
                        text.typeface = medium
                        text.textSize = l.px(18f)
                        text.color = c.on
                        drawLine(canvas, control?.name?.take(1)?.uppercase().orEmpty(), r.left, r.right, r.top, r.height(), center = true)
                    }
                }
                else -> Unit
            }
        }
    }

    /** The bar with elapsed time under its left end and the length under its right; a knob when the app can seek. */
    private fun drawProgress(canvas: Canvas, l: MediaLayout, info: PlaybackInfo, positionMs: Long, area: PixelRect, pressed: Boolean) {
        val bar = l.px(if (pressed) 6f else 4f)
        val radius = bar / 2f
        val top = area.top + l.px(4f)
        rect.set(area.left.toFloat(), top, area.right.toFloat(), top + bar)
        fill.color = c.track
        canvas.drawRoundRect(rect, radius, radius, fill)
        val duration = info.position.durationMs
        if (duration > 0) {
            val fraction = (positionMs.toFloat() / duration).coerceIn(0f, 1f)
            rect.right = rect.left + rect.width() * fraction
            fill.color = c.on
            canvas.drawRoundRect(rect, radius, radius, fill)
            if (info.canSeek) canvas.drawCircle(rect.right, rect.centerY(), l.px(7f), fill)
        }
        text.typeface = medium
        text.textSize = l.px(14f)
        text.color = c.variant
        text.fontFeatureSettings = "tnum"
        val lineTop = top + bar + l.px(4f)
        val line = l.px(18f)
        val half = area.width / 2f
        drawLine(canvas, PlaybackPosition.format(positionMs), area.left.toFloat(), area.left + half, lineTop, line, center = false)
        if (duration > 0) {
            val value = PlaybackPosition.format(duration)
            val width = text.measureText(value)
            drawLine(canvas, value, area.right - min(width, half), area.right.toFloat(), lineTop, line, center = false)
        }
        text.fontFeatureSettings = null
    }

    private fun drawMessage(canvas: Canvas, f: MediaFrame, m: MediaMessage) {
        val l = f.layout
        val area = l.messageRect ?: return
        text.typeface = semibold
        text.textSize = l.px(MediaLayout.MESSAGE_TITLE_DP)
        text.color = c.on
        val width = area.width
        val title = staticLayout(m.title, width, 2)
        var detail: StaticLayout? = null
        val detailText = m.detail
        if (detailText != null) {
            val titlePaint = TextPaint(text)
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(MediaLayout.MESSAGE_TEXT_DP)
            text.color = c.variant
            detail = staticLayout(detailText, width, 4)
            text.set(titlePaint)
        }
        val gap = l.px(10f)
        val total = title.height + (detail?.let { it.height + gap } ?: 0f).toInt()
        var y = area.top + max(0f, (area.height - total) / 2f)
        canvas.save()
        canvas.translate(area.left.toFloat(), y)
        title.draw(canvas)
        canvas.restore()
        y += title.height + gap
        if (detail != null) {
            canvas.save()
            canvas.translate(area.left.toFloat(), y)
            detail.draw(canvas)
            canvas.restore()
        }
        val button = l.messageButton ?: return
        val r = rectOf(button)
        val radius = r.height() / 2f
        fill.color = c.play
        canvas.drawRoundRect(r, radius, radius, fill)
        if (f.pressed == MediaTarget.Action) {
            fill.color = (c.onPlay and 0x00FFFFFF) or 0x1F000000
            canvas.drawRoundRect(r, radius, radius, fill)
        }
        text.typeface = medium
        text.textSize = l.px(MediaLayout.MESSAGE_TEXT_DP)
        text.color = c.onPlay
        drawLine(canvas, m.actionLabel.orEmpty(), r.left + l.px(16f), r.right - l.px(16f), r.top, r.height(), center = true)
    }

    private fun drawKeyboard(canvas: Canvas, f: MediaFrame, area: PixelRect) {
        val l = f.layout
        // The keys sit on the card itself.
        val corner = l.px(12f)
        for (key in l.keys) {
            val r = rectOf(key.rect)
            val background = when (key.key) {
                Key.Search -> c.play
                Key.Backspace, Key.Mode -> c.special
                else -> c.tonal
            }
            fill.color = background
            canvas.drawRoundRect(r, corner, corner, fill)
            val onColor = if (key.key == Key.Search) c.onPlay else c.on
            if (f.pressed == MediaTarget.KeyTarget(key.key)) {
                fill.color = if (key.key == Key.Search) (c.onPlay and 0x00FFFFFF) or 0x1F000000 else c.pressed
                canvas.drawRoundRect(r, corner, corner, fill)
            }
            val glyphSize = l.px(24f)
            when (val k = key.key) {
                is Key.Text -> {
                    text.typeface = Typeface.DEFAULT
                    text.textSize = min(l.px(22f), r.height() * 0.5f)
                    text.color = onColor
                    drawLine(canvas, k.text, r.left, r.right, r.top, r.height(), center = true)
                }
                Key.Backspace -> drawGlyph(canvas, Glyph.BACKSPACE, r.centerX(), r.centerY(), glyphSize, onColor)
                Key.Search -> drawGlyph(canvas, Glyph.SEARCH, r.centerX(), r.centerY(), glyphSize, onColor)
                Key.Space -> {
                    text.typeface = Typeface.DEFAULT
                    text.textSize = min(l.px(16f), r.height() * 0.4f)
                    text.color = c.variant
                    drawLine(canvas, "space", r.left, r.right, r.top, r.height(), center = true)
                }
                Key.Mode -> {
                    text.typeface = medium
                    text.textSize = min(l.px(16f), r.height() * 0.4f)
                    text.color = onColor
                    drawLine(canvas, if (f.model.numbers) "ABC" else "?123", r.left, r.right, r.top, r.height(), center = true)
                }
            }
        }
    }

    /**
     * Art cropped to a rounded square, or [placeholder] on a grey square
     * without any. With [contain], the image is fitted rather than cropped
     * (app icons).
     */
    private fun drawArt(canvas: Canvas, key: ArtKey?, target: RectF, corner: Float, placeholder: Glyph, contain: Boolean = false) {
        val bitmap = art(key)
        if (bitmap != null && !bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0) {
            if (contain) {
                val s = min(target.width() / bitmap.width, target.height() / bitmap.height)
                val w = bitmap.width * s
                val h = bitmap.height * s
                rect.set(target.centerX() - w / 2f, target.centerY() - h / 2f, target.centerX() + w / 2f, target.centerY() + h / 2f)
                canvas.drawBitmap(bitmap, null, rect, artPaint)
                return
            }
            val s = max(target.width() / bitmap.width, target.height() / bitmap.height)
            matrix.setScale(s, s)
            matrix.postTranslate(target.left + (target.width() - bitmap.width * s) / 2f, target.top + (target.height() - bitmap.height * s) / 2f)
            val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            shader.setLocalMatrix(matrix)
            artPaint.shader = shader
            canvas.drawRoundRect(target, corner, corner, artPaint)
            artPaint.shader = null
            return
        }
        fill.color = c.tonal
        canvas.drawRoundRect(target, corner, corner, fill)
        drawGlyph(canvas, placeholder, target.centerX(), target.centerY(), target.width() * 0.42f, c.variant)
    }

    /** An icon in one colour, fitted in [target]. */
    private fun drawTinted(canvas: Canvas, bitmap: Bitmap, target: RectF, color: Int) {
        val s = min(target.width() / bitmap.width, target.height() / bitmap.height)
        val w = bitmap.width * s
        val h = bitmap.height * s
        rect.set(target.centerX() - w / 2f, target.centerY() - h / 2f, target.centerX() + w / 2f, target.centerY() + h / 2f)
        artPaint.colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(bitmap, null, rect, artPaint)
        artPaint.colorFilter = null
    }

    private fun drawGlyph(canvas: Canvas, glyph: Glyph, cx: Float, cy: Float, size: Float, color: Int, alpha: Int = 255) {
        val s = size / GLYPH_UNITS
        canvas.save()
        canvas.translate(cx - size / 2f, cy - size / 2f)
        canvas.scale(s, s)
        glyphFill.color = color
        glyphFill.alpha = alpha * Color.alpha(color) / 255
        canvas.drawPath(glyph.path, glyphFill)
        canvas.restore()
    }

    /** One line, ellipsized to fit between [left] and [right], centred vertically in a [height] line at [top]. */
    private fun drawLine(canvas: Canvas, value: String, left: Float, right: Float, top: Float, height: Float, center: Boolean) {
        val width = right - left
        if (width <= 0f || value.isEmpty()) return
        val shown = TextUtils.ellipsize(value, text, width, TextUtils.TruncateAt.END).toString()
        val x = if (center) left + (width - text.measureText(shown)) / 2f else left
        canvas.drawText(shown, x, baseline(top, height), text)
    }

    private fun staticLayout(value: String, width: Int, maxLines: Int): StaticLayout =
        StaticLayout.Builder.obtain(value, 0, value.length, TextPaint(text), width.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

    private fun baseline(top: Float, height: Float): Float {
        val metrics = text.fontMetrics
        return top + (height - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
    }

    private fun rectOf(r: PixelRect) = RectF(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())

    /** rustauto's own 24-unit glyphs (Material shapes, and the dashboard's transport buttons). */
    private enum class Glyph(data: String) {
        BACK("M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z"),
        CHEVRON("M10 6L8.59 7.41 13.17 12l-4.58 4.59L10 18l6-6z"),
        CHEVRON_DOWN("M7.41 8.59L12 13.17l4.59-4.58L18 10l-6 6-6-6 1.41-1.41z"),
        SEARCH(
            "M15.5 14h-.79l-.28-.27C15.41 12.59 16 11.11 16 9.5 16 5.91 13.09 3 9.5 3S3 5.91 3 9.5 5.91 16 9.5 16" +
                "c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5z" +
                "M9.5 14C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z",
        ),
        BROWSE("M3 13h2v-2H3v2zm0 4h2v-2H3v2zm0-8h2V7H3v2zm4 4h14v-2H7v2zm0 4h14v-2H7v2zM7 7v2h14V7H7z"),
        QUEUE(
            "M15 6H3v2h12V6zm0 4H3v2h12v-2zM3 16h8v-2H3v2zM17 6v8.18c-.31-.11-.65-.18-1-.18-1.66 0-3 1.34-3 3s1.34 3 3 3 " +
                "3-1.34 3-3V8h3V6h-5z",
        ),
        EQUALIZER("M10 20h4V4h-4v16zm-6 0h4v-8H4v8zM16 9v11h4V9h-4z"),
        MUSIC("M12 3v10.55c-.59-.34-1.27-.55-2-.55-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4V7h4V3h-6z"),
        FOLDER("M10 4H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2h-8l-2-2z"),
        DOWNLOADED("M5 18h14v2H5v-2zm4.6-2.7L5 10.7l2-1.9 2.6 2.6L17 4l2 2-9.4 9.3z"),
        CHECK("M9 16.17L4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z"),
        PLAY("M8 5.5v13l11-6.5z"),
        PAUSE("M6 5h4v14H6zM14 5h4v14h-4z"),
        NEXT("M5.5 6v12l9-6zM16 6h2.5v12H16z"),
        PREVIOUS("M18.5 6v12l-9-6zM5.5 6h2.5v12H5.5z"),
        BACKSPACE(
            "M22 3H7c-0.69 0-1.23 0.35-1.59 0.88L0 12l5.41 8.11c0.36 0.53 0.9 0.89 1.59 0.89h15c1.1 0 2-0.9 2-2V5c0-1.1-0.9-2-2-2z" +
                "M22 19H7.07L2.4 12l4.66-7H22v14z" +
                "M10.41 17L14 13.41 17.59 17 19 15.59 15.41 12 19 8.41 17.59 7 14 10.59 10.41 7 9 8.41 12.59 12 9 15.59z",
        ),
        ;

        val path: Path = PathParser.createPathFromPathData(data).apply { fillType = Path.FillType.EVEN_ODD }
    }

    private companion object {
        const val TAG = "rustauto"
        const val GLYPH_UNITS = 24f
        const val DISABLED_ALPHA = 100
        const val PAINTS_PER_LOG = 120

        const val CORNER_DP = 28f

        /** Over album art when it's pressed. */
        val PRESSED_ON_ART = Color.argb(56, 0, 0, 0)
    }

    /**
     * The colours the media screen draws with: the theme's on its surface,
     * or white on the blurred art for Now Playing ([MUSIC]).
     */
    private data class Ink(
        val on: Int,
        val variant: Int,
        val tonal: Int,
        val pressed: Int,
        val track: Int,
        val divider: Int,
        /** Backspace and the numbers key. */
        val special: Int,
        /** Play/Pause and a message's button. */
        val play: Int,
        val onPlay: Int,
        /** Words on a [variant] badge. */
        val under: Int,
    ) {
        companion object {
            val MUSIC = Ink(
                on = CarTheme.ON_MUSIC,
                variant = CarTheme.ON_MUSIC_VARIANT,
                tonal = 0x2EFFFFFF,
                pressed = CarTheme.MUSIC_PRESSED,
                track = CarTheme.MUSIC_TRACK,
                divider = 0x1FFFFFFF,
                special = 0x40FFFFFF,
                play = CarTheme.MUSIC_PLAY,
                onPlay = CarTheme.ON_MUSIC_PLAY,
                under = CarTheme.MUSIC_BASE,
            )

            fun of(t: CarTheme) = Ink(
                on = t.onSurface,
                variant = t.onSurfaceVariant,
                tonal = t.surfaceTonal,
                pressed = t.pressed,
                track = t.surfaceTonal,
                divider = (t.onSurface and 0x00FFFFFF) or 0x1F000000,
                special = if (t.night) 0xFF3A3A3F.toInt() else 0xFFDCD8D2.toInt(),
                play = t.accent,
                onPlay = t.onAccent,
                under = t.surface or 0xFF000000.toInt(),
            )
        }
    }
}
