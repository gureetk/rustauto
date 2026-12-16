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
)

/**
 * Paints the media screen ([MediaFrame]) in an opaque layer over the map,
 * beside rustauto's rail: the header, tabs, lists and grids with the app's
 * art, the Now Playing view, messages and the keyboard. The style follows
 * rustauto's dashboard: dark panels, rounded art, white text and buttons,
 * blue for what's selected.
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
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val rect = RectF()
    private val medium = Typeface.create(Typeface.DEFAULT, 500, false)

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

    override fun needsPaint(): Boolean = painted.get() != frame.get()

    override fun paint(canvas: Canvas) {
        val current = frame.get()
        val start = SystemClock.elapsedRealtimeNanos()
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (current != null) {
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
        fill.color = PANEL
        canvas.drawRect(rectOf(l.area), fill)
        drawHeader(canvas, f)
        l.tabRow?.let { row ->
            fill.color = DIVIDER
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
        fill.color = DIVIDER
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
            fill.color = if (button.target == MediaTarget.Back) PANEL else BUTTON
            canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
            if (f.pressed == button.target) {
                fill.color = PRESSED_LIGHT
                canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
            }
            drawGlyph(canvas, glyph, r.centerX(), r.centerY(), l.px(24f), Color.WHITE)
        }

        l.chip?.let { chip ->
            val r = rectOf(chip)
            val switchable = m.apps.size > 1
            val radius = r.height() / 2f
            if (switchable) {
                fill.color = BUTTON
                canvas.drawRoundRect(r, radius, radius, fill)
                if (f.pressed == MediaTarget.Apps) {
                    fill.color = PRESSED_LIGHT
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
            text.color = Color.WHITE
            drawLine(canvas, m.app?.label.orEmpty(), textLeft, r.right - l.px(14f) - chevron, r.top, r.height(), center = false)
            if (switchable) {
                drawGlyph(canvas, Glyph.CHEVRON_DOWN, r.right - l.px(14f) - l.px(MediaLayout.CHEVRON_DP) / 2f, r.centerY(), l.px(MediaLayout.CHEVRON_DP), SECONDARY)
            }
        }

        val title = l.title
        val titleText = l.titleText
        if (title != null && titleText != null) {
            text.typeface = medium
            text.textSize = l.px(MediaLayout.HEADER_TEXT_DP)
            text.color = Color.WHITE
            drawLine(canvas, titleText, title.left.toFloat(), title.right.toFloat(), title.top.toFloat(), title.height.toFloat(), center = false)
        }

        l.searchBox?.let { box ->
            val r = rectOf(box)
            val radius = r.height() / 2f
            fill.color = BUTTON
            canvas.drawRoundRect(r, radius, radius, fill)
            if (f.pressed == MediaTarget.SearchBox) {
                fill.color = PRESSED_LIGHT
                canvas.drawRoundRect(r, radius, radius, fill)
            }
            val glyph = l.px(22f)
            drawGlyph(canvas, Glyph.SEARCH, r.left + l.px(14f) + glyph / 2f, r.centerY(), glyph, SECONDARY)
            val left = r.left + l.px(14f) + glyph + l.px(10f)
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(18f)
            if (m.query.isEmpty()) {
                text.color = SECONDARY
                drawLine(canvas, "Search ${m.app?.label.orEmpty()}".trim(), left, r.right - l.px(16f), r.top, r.height(), center = false)
            } else {
                text.color = Color.WHITE
                drawLine(canvas, m.query, left, r.right - l.px(20f), r.top, r.height(), center = false)
            }
            if (m.keyboard) {
                // A caret after the text.
                val shown = min(text.measureText(m.query), r.right - l.px(20f) - left)
                fill.color = ACCENT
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
            fill.color = SELECTED
            canvas.drawRoundRect(r, radius, radius, fill)
        }
        if (f.pressed == MediaTarget.Tab(slot.index)) {
            fill.color = PRESSED_LIGHT
            canvas.drawRoundRect(r, radius, radius, fill)
        }
        val colour = if (selected) ACCENT else SECONDARY
        text.typeface = medium
        text.textSize = l.px(MediaLayout.TAB_TEXT_DP)
        text.color = if (selected) Color.WHITE else SECONDARY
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
            fill.color = SCROLLBAR
            rect.set(x - l.px(3f), top, x, top + thumb)
            canvas.drawRoundRect(rect, l.px(2f), l.px(2f), fill)
        }
    }

    private fun drawGroup(canvas: Canvas, l: MediaLayout, cell: MediaCell) {
        text.typeface = medium
        text.textSize = l.px(MediaLayout.GROUP_TEXT_DP)
        text.color = ACCENT
        val r = rectOf(cell.rect)
        drawLine(canvas, cell.title, r.left + l.px(8f), r.right, r.top + l.px(8f), r.height() - l.px(8f), center = false)
    }

    private fun drawRow(canvas: Canvas, f: MediaFrame, cell: MediaCell, divider: Boolean) {
        val l = f.layout
        val item = cell.item ?: return
        val r = rectOf(cell.rect)
        if (f.pressed == cell.target) {
            fill.color = PRESSED_LIGHT
            canvas.drawRoundRect(r, l.px(8f), l.px(8f), fill)
        }
        val pad = l.px(8f)
        var left = r.left + pad
        if (item.style.category) {
            val size = l.px(MediaLayout.CATEGORY_ICON_DP)
            val bitmap = art(item.art)
            if (bitmap != null) {
                drawTinted(canvas, bitmap, RectF(left, r.centerY() - size / 2f, left + size, r.centerY() + size / 2f), Color.WHITE)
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
            drawGlyph(canvas, Glyph.CHEVRON, right - glyph / 2f, r.centerY(), glyph, SECONDARY)
            right -= glyph + l.px(8f)
        }
        if (cell.current) {
            drawGlyph(canvas, Glyph.EQUALIZER, right - glyph / 2f, r.centerY(), glyph, ACCENT)
            right -= glyph + l.px(8f)
        }
        if (item.downloaded) {
            drawGlyph(canvas, Glyph.DOWNLOADED, right - glyph / 2f, r.centerY(), l.px(20f), SECONDARY)
            right -= glyph + l.px(8f)
        }
        if (item.played) {
            drawGlyph(canvas, Glyph.CHECK, right - glyph / 2f, r.centerY(), l.px(20f), SECONDARY)
            right -= glyph + l.px(8f)
        }

        val titleLine = l.px(24f)
        val subtitleLine = if (cell.subtitle.isNotEmpty() || item.explicit) l.px(20f) else 0f
        val progressLine = if (item.progress != null && !item.played) l.px(10f) else 0f
        val top = r.top + (r.height() - titleLine - subtitleLine - progressLine) / 2f
        text.typeface = medium
        text.textSize = l.px(MediaLayout.ROW_TITLE_DP)
        text.color = if (cell.current) ACCENT else Color.WHITE
        drawLine(canvas, cell.title, left, right, top, titleLine, center = false)
        if (subtitleLine > 0f) {
            var textLeft = left
            if (item.explicit) textLeft += drawExplicit(canvas, l, textLeft, top + titleLine, subtitleLine)
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(MediaLayout.ROW_TEXT_DP)
            text.color = SECONDARY
            drawLine(canvas, cell.subtitle, textLeft, right, top + titleLine, subtitleLine, center = false)
        }
        item.progress?.takeIf { !item.played }?.let { progress ->
            val y = top + titleLine + subtitleLine + l.px(4f)
            val width = min(right - left, l.px(160f))
            fill.color = TRACK
            rect.set(left, y, left + width, y + l.px(3f))
            canvas.drawRoundRect(rect, l.px(2f), l.px(2f), fill)
            fill.color = ACCENT
            rect.right = left + width * progress.coerceIn(0f, 1f)
            canvas.drawRoundRect(rect, l.px(2f), l.px(2f), fill)
        }
        if (divider) {
            fill.color = DIVIDER
            canvas.drawRect(left, r.bottom - l.px(1f), r.right - pad, r.bottom, fill)
        }
    }

    /** The "E" badge for explicit items; returns the width it took. */
    private fun drawExplicit(canvas: Canvas, l: MediaLayout, left: Float, top: Float, height: Float): Float {
        val size = l.px(16f)
        val y = top + (height - size) / 2f
        fill.color = SECONDARY
        rect.set(left, y, left + size, y + size)
        canvas.drawRoundRect(rect, l.px(3f), l.px(3f), fill)
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = l.px(11f)
        text.color = PANEL
        drawLine(canvas, "E", left, left + size, y, size, center = true)
        return size + l.px(6f)
    }

    private fun drawTile(canvas: Canvas, f: MediaFrame, cell: MediaCell) {
        val l = f.layout
        val item = cell.item ?: return
        val r = rectOf(cell.rect)
        if (item.style.category) {
            val corner = l.px(12f)
            fill.color = CARD
            canvas.drawRoundRect(r, corner, corner, fill)
            if (f.pressed == cell.target) {
                fill.color = PRESSED_LIGHT
                canvas.drawRoundRect(r, corner, corner, fill)
            }
            val size = l.px(32f)
            val bitmap = art(item.art)
            val textTop = if (bitmap != null) {
                drawTinted(canvas, bitmap, RectF(r.centerX() - size / 2f, r.top + l.px(14f), r.centerX() + size / 2f, r.top + l.px(14f) + size), Color.WHITE)
                r.top + l.px(14f) + size + l.px(6f)
            } else {
                r.top
            }
            text.typeface = medium
            text.textSize = l.px(15f)
            text.color = Color.WHITE
            drawLine(canvas, cell.title, r.left + l.px(10f), r.right - l.px(10f), textTop, r.bottom - textTop - l.px(8f), center = true)
            return
        }
        val artRect = RectF(r.left, r.top, r.right, r.top + r.width())
        drawArt(canvas, item.art, artRect, l.px(10f), if (item.browsable) Glyph.FOLDER else Glyph.MUSIC)
        if (f.pressed == cell.target) {
            fill.color = PRESSED_LIGHT
            canvas.drawRoundRect(artRect, l.px(10f), l.px(10f), fill)
        }
        if (cell.current) {
            val badge = l.px(32f)
            fill.color = ACCENT
            canvas.drawCircle(artRect.right - badge * 0.75f, artRect.bottom - badge * 0.75f, badge / 2f, fill)
            drawGlyph(canvas, Glyph.EQUALIZER, artRect.right - badge * 0.75f, artRect.bottom - badge * 0.75f, l.px(20f), DARK_TEXT)
        }
        val top = artRect.bottom + l.px(6f)
        text.typeface = medium
        text.textSize = l.px(15f)
        text.color = if (cell.current) ACCENT else Color.WHITE
        drawLine(canvas, cell.title, r.left + l.px(2f), r.right - l.px(2f), top, l.px(22f), center = false)
        if (cell.subtitle.isNotEmpty()) {
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(13f)
            text.color = SECONDARY
            drawLine(canvas, cell.subtitle, r.left + l.px(2f), r.right - l.px(2f), top + l.px(22f), l.px(18f), center = false)
        }
    }

    private fun drawQueueRow(canvas: Canvas, f: MediaFrame, cell: MediaCell) {
        val l = f.layout
        val r = rectOf(cell.rect)
        if (cell.current) {
            fill.color = SELECTED
            canvas.drawRoundRect(r, l.px(8f), l.px(8f), fill)
        }
        if (f.pressed == cell.target) {
            fill.color = PRESSED_LIGHT
            canvas.drawRoundRect(r, l.px(8f), l.px(8f), fill)
        }
        val pad = l.px(8f)
        val size = l.px(MediaLayout.QUEUE_ART_DP)
        drawArt(canvas, cell.art, RectF(r.left + pad, r.centerY() - size / 2f, r.left + pad + size, r.centerY() + size / 2f), l.px(6f), Glyph.MUSIC)
        val left = r.left + pad + size + l.px(14f)
        var right = r.right - pad
        if (cell.current) {
            val glyph = l.px(22f)
            drawGlyph(canvas, Glyph.EQUALIZER, right - glyph / 2f, r.centerY(), glyph, ACCENT)
            right -= glyph + l.px(8f)
        }
        val titleLine = l.px(22f)
        val subtitleLine = if (cell.subtitle.isNotEmpty()) l.px(20f) else 0f
        val top = r.top + (r.height() - titleLine - subtitleLine) / 2f
        text.typeface = medium
        text.textSize = l.px(17f)
        text.color = if (cell.current) ACCENT else Color.WHITE
        drawLine(canvas, cell.title, left, right, top, titleLine, center = false)
        if (subtitleLine > 0f) {
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(14f)
            text.color = SECONDARY
            drawLine(canvas, cell.subtitle, left, right, top + titleLine, subtitleLine, center = false)
        }
    }

    private fun drawAppTile(canvas: Canvas, f: MediaFrame, cell: MediaCell) {
        val l = f.layout
        val r = rectOf(cell.rect)
        val corner = l.px(14f)
        fill.color = if (cell.current) SELECTED else CARD
        canvas.drawRoundRect(r, corner, corner, fill)
        if (f.pressed == cell.target) {
            fill.color = PRESSED_LIGHT
            canvas.drawRoundRect(r, corner, corner, fill)
        }
        val size = l.px(MediaLayout.APP_ICON_DP)
        val top = r.top + l.px(16f)
        drawArt(canvas, cell.art, RectF(r.centerX() - size / 2f, top, r.centerX() + size / 2f, top + size), l.px(14f), Glyph.MUSIC, contain = true)
        text.typeface = medium
        text.textSize = l.px(15f)
        text.color = Color.WHITE
        drawLine(canvas, cell.title, r.left + l.px(8f), r.right - l.px(8f), top + size + l.px(8f), l.px(24f), center = true)
    }

    private fun drawPlayback(canvas: Canvas, f: MediaFrame, slots: PlaybackSlots) {
        val l = f.layout
        val info = f.model.playback ?: return
        slots.art?.let { drawArt(canvas, info.art, rectOf(it), l.px(14f), Glyph.MUSIC) }

        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = l.px(MediaLayout.TITLE_TEXT_DP)
        text.color = Color.WHITE
        drawLine(canvas, info.title.ifEmpty { f.model.app?.label.orEmpty() }, slots.title.left.toFloat(), slots.title.right.toFloat(), slots.title.top.toFloat(), slots.title.height.toFloat(), center = false)
        text.typeface = Typeface.DEFAULT
        text.textSize = l.px(MediaLayout.SUBTITLE_TEXT_DP)
        text.color = SECONDARY
        drawLine(canvas, info.subtitle, slots.subtitle.left.toFloat(), slots.subtitle.right.toFloat(), slots.subtitle.top.toFloat(), slots.subtitle.height.toFloat(), center = false)
        slots.album?.let { album ->
            text.textSize = l.px(MediaLayout.ALBUM_TEXT_DP)
            text.color = TERTIARY
            drawLine(canvas, info.album, album.left.toFloat(), album.right.toFloat(), album.top.toFloat(), album.height.toFloat(), center = false)
        }

        drawProgress(canvas, l, info, f.positionMs, slots.progress, f.pressed == MediaTarget.Seek)

        for (button in slots.controls) {
            val r = rectOf(button.rect)
            val radius = min(r.width(), r.height()) / 2f
            val pressed = f.pressed == button.target
            when (val target = button.target) {
                MediaTarget.PlayPause -> {
                    fill.color = Color.WHITE
                    canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
                    if (pressed) {
                        fill.color = PRESSED_DARK
                        canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
                    }
                    val glyph = if (info.playing || info.buffering) Glyph.PAUSE else Glyph.PLAY
                    drawGlyph(canvas, glyph, r.centerX(), r.centerY(), l.px(36f), DARK_TEXT)
                }
                MediaTarget.Previous, MediaTarget.Next -> {
                    val enabled = if (target == MediaTarget.Previous) info.canPrevious else info.canNext
                    fill.color = BUTTON
                    fill.alpha = if (enabled) 255 else DISABLED_ALPHA
                    canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
                    fill.alpha = 255
                    if (pressed) {
                        fill.color = PRESSED_LIGHT
                        canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
                    }
                    val glyph = if (target == MediaTarget.Previous) Glyph.PREVIOUS else Glyph.NEXT
                    drawGlyph(canvas, glyph, r.centerX(), r.centerY(), l.px(28f), Color.WHITE, if (enabled) 255 else DISABLED_ALPHA)
                }
                is MediaTarget.Custom -> {
                    if (pressed) {
                        fill.color = PRESSED_LIGHT
                        canvas.drawCircle(r.centerX(), r.centerY(), radius, fill)
                    }
                    val control = info.custom.firstOrNull { it.action == target.action }
                    val bitmap = art(control?.icon)
                    val size = l.px(26f)
                    if (bitmap != null) {
                        drawTinted(canvas, bitmap, RectF(r.centerX() - size / 2f, r.centerY() - size / 2f, r.centerX() + size / 2f, r.centerY() + size / 2f), Color.WHITE)
                    } else {
                        // No icon: the first letter of its name.
                        text.typeface = medium
                        text.textSize = l.px(18f)
                        text.color = Color.WHITE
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
        fill.color = TRACK
        canvas.drawRoundRect(rect, radius, radius, fill)
        val duration = info.position.durationMs
        if (duration > 0) {
            val fraction = (positionMs.toFloat() / duration).coerceIn(0f, 1f)
            rect.right = rect.left + rect.width() * fraction
            fill.color = Color.WHITE
            canvas.drawRoundRect(rect, radius, radius, fill)
            if (info.canSeek) canvas.drawCircle(rect.right, rect.centerY(), l.px(7f), fill)
        }
        text.typeface = Typeface.DEFAULT
        text.textSize = l.px(13f)
        text.color = SECONDARY
        val lineTop = top + bar + l.px(4f)
        val line = l.px(18f)
        val half = area.width / 2f
        drawLine(canvas, PlaybackPosition.format(positionMs), area.left.toFloat(), area.left + half, lineTop, line, center = false)
        if (duration > 0) {
            val value = PlaybackPosition.format(duration)
            val width = text.measureText(value)
            drawLine(canvas, value, area.right - min(width, half), area.right.toFloat(), lineTop, line, center = false)
        }
    }

    private fun drawMessage(canvas: Canvas, f: MediaFrame, m: MediaMessage) {
        val l = f.layout
        val area = l.messageRect ?: return
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = l.px(MediaLayout.MESSAGE_TITLE_DP)
        text.color = Color.WHITE
        val width = area.width
        val title = staticLayout(m.title, width, 2)
        var detail: StaticLayout? = null
        val detailText = m.detail
        if (detailText != null) {
            val titlePaint = TextPaint(text)
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(MediaLayout.MESSAGE_TEXT_DP)
            text.color = SECONDARY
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
        fill.color = ACCENT
        canvas.drawRoundRect(r, radius, radius, fill)
        if (f.pressed == MediaTarget.Action) {
            fill.color = PRESSED_DARK
            canvas.drawRoundRect(r, radius, radius, fill)
        }
        text.typeface = medium
        text.textSize = l.px(MediaLayout.MESSAGE_TEXT_DP)
        text.color = DARK_TEXT
        drawLine(canvas, m.actionLabel.orEmpty(), r.left + l.px(16f), r.right - l.px(16f), r.top, r.height(), center = true)
    }

    private fun drawKeyboard(canvas: Canvas, f: MediaFrame, area: PixelRect) {
        val l = f.layout
        fill.color = KEYBOARD
        canvas.drawRect(rectOf(area), fill)
        val corner = l.px(8f)
        for (key in l.keys) {
            val r = rectOf(key.rect)
            val background = when (key.key) {
                Key.Search -> ACCENT
                Key.Backspace, Key.Mode -> KEY_SPECIAL
                else -> BUTTON
            }
            fill.color = background
            canvas.drawRoundRect(r, corner, corner, fill)
            if (f.pressed == MediaTarget.KeyTarget(key.key)) {
                fill.color = if (background == ACCENT) PRESSED_DARK else PRESSED_LIGHT
                canvas.drawRoundRect(r, corner, corner, fill)
            }
            val onColor = if (background == ACCENT) DARK_TEXT else Color.WHITE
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
                    text.color = SECONDARY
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
        fill.color = BUTTON
        canvas.drawRoundRect(target, corner, corner, fill)
        drawGlyph(canvas, placeholder, target.centerX(), target.centerY(), target.width() * 0.42f, PLACEHOLDER)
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

        val PANEL = Color.rgb(16, 18, 21)
        val CARD = Color.rgb(32, 33, 36)
        val BUTTON = Color.rgb(44, 47, 53)
        val KEY_SPECIAL = Color.rgb(60, 64, 67)
        val KEYBOARD = Color.rgb(24, 26, 30)
        val TRACK = Color.rgb(60, 64, 67)
        val DIVIDER = Color.rgb(40, 42, 46)
        val SELECTED = Color.rgb(35, 50, 71)
        val ACCENT = Color.rgb(138, 180, 248)
        val SECONDARY = Color.rgb(189, 193, 198)
        val TERTIARY = Color.rgb(154, 160, 166)
        val DARK_TEXT = Color.rgb(32, 33, 36)
        val PLACEHOLDER = Color.rgb(95, 99, 104)
        val SCROLLBAR = Color.argb(110, 255, 255, 255)
        val PRESSED_LIGHT = Color.argb(48, 255, 255, 255)
        val PRESSED_DARK = Color.argb(56, 0, 0, 0)
    }
}
