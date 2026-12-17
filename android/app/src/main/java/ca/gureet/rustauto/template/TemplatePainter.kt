package ca.gureet.rustauto.template

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import androidx.core.graphics.PathParser
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.overlay.AppImage
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.WidgetCards
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Everything a car app's screen shows at one moment. */
data class TemplateFrame(
    val screen: CarScreen,
    val layout: TemplateLayout,
    val state: TemplateState,
    /** What's under the driver's finger. */
    val pressed: TemplateTarget?,
    val toast: String?,
    /** Day or night colours, the same as the dashboard's. */
    val theme: CarTheme = CarTheme.NIGHT,
)

/**
 * Paints a car app's screen ([CarScreen], placed by [TemplateLayout]) in a
 * transparent layer over the map: the search card or action strip and the
 * map buttons' pill, the card or panel with the app's header, list, message
 * and buttons, the search box and keyboard, and toasts. The style is the
 * dashboard's: [CarTheme.surface] widget cards with 28 dp corners, tonal
 * rows and buttons, and the accent only for the app's primary action.
 *
 * Painted on the compositor's GL thread, only when the frame changes.
 */
class TemplatePainter : CanvasLayer.Painter {
    private val frame = AtomicReference<TemplateFrame?>(null)
    private val painted = AtomicReference<TemplateFrame?>(null)
    private val cards = WidgetCards()

    /** The colours of the frame being painted. */
    private var t: CarTheme = CarTheme.NIGHT

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()
    private val medium = Typeface.create(Typeface.DEFAULT, 500, false)
    private val icons = IconCache()

    // Used by the layout on the main thread, separate from the painting paints.
    private val measurePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = medium }

    /** Measures text the way the painter draws it. Main thread. */
    val measure = TextMeasure { value, size ->
        synchronized(measurePaint) {
            measurePaint.textSize = size
            measurePaint.measureText(value)
        }
    }

    /** Sets what to paint next, or null for nothing. Any thread. */
    fun show(next: TemplateFrame?) {
        frame.set(next)
    }

    override fun needsPaint(): Boolean = painted.get() != frame.get()

    override fun paint(canvas: Canvas) {
        val current = frame.get()
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (current != null) {
            t = current.theme
            try {
                paintFrame(canvas, current)
            } catch (e: RuntimeException) {
                // A bad image or text from the app must not stop the video.
                Log.w(TAG, "template paint failed", e)
            }
        }
        painted.set(current)
    }

    private fun paintFrame(canvas: Canvas, f: TemplateFrame) {
        val l = f.layout
        val screen = f.screen
        val corner = l.px(CORNER_DP)
        l.panel?.let { panel -> cards.draw(canvas, rectOf(panel), corner, t, l.density * l.scale) }
        l.card?.let { card -> cards.draw(canvas, rectOf(card), corner, t, l.density * l.scale) }

        // The card's contents are drawn at its own scale, smaller on a small map.
        val inner = l.forContent().let { if (it === l) f else f.copy(layout = it) }
        l.header?.let { drawHeader(canvas, inner, it) }
        l.searchBox?.let { drawSearchBox(canvas, inner, it) }
        l.content?.let { drawContent(canvas, inner, it) }
        for (slot in l.buttons) drawBottomButton(canvas, inner.layout, slot, f.pressed)
        // The app's home list: its Search as a search box at the top of the card.
        if (l.card != null) l.searchAction?.let { drawSearchAction(canvas, inner.layout, it, l.searchHint, f.pressed) }
        l.actionCard?.let { card ->
            // The search card: the app's Search as a search box, its other actions as tonal chips.
            cards.draw(canvas, rectOf(card), corner, t, l.density * l.scale)
            l.searchAction?.let { drawSearchAction(canvas, l, it, l.searchHint, f.pressed) }
            for (slot in l.strip) drawChip(canvas, l, slot, f.pressed)
        }
        if (l.actionCard == null) {
            l.stripPill?.let { pill -> cards.draw(canvas, rectOf(pill), min(pill.width, pill.height) / 2f, t, l.density * l.scale) }
            for (slot in l.strip) {
                val inPill = l.stripPill?.let { contains(it, slot.rect) } == true
                if (inPill) drawPillButton(canvas, l, slot, f.pressed) else drawMapButton(canvas, l, slot, f.pressed)
            }
        }
        l.mapPill?.let { pill -> cards.draw(canvas, rectOf(pill), pill.width / 2f, t, l.density * l.scale) }
        for (slot in l.mapStrip) drawPillButton(canvas, l, slot, f.pressed)
        l.keyboard?.let { drawKeyboard(canvas, f, it) }
        val toast = f.toast
        val toastRect = l.toast
        if (toast != null && toastRect != null) drawToast(canvas, l, toastRect, toast)
        if (screen.loading && l.content == null) drawLoading(canvas, inner.layout, l.panel ?: l.card ?: return)
    }

    /** The app's tint [color], made opaque, or the theme's text colour if it would vanish on the cards. */
    private fun readable(color: Int): Int {
        val solid = color or (0xFF shl 24)
        val lum = luminance(solid)
        return if ((t.night && lum < 0.25f) || (!t.night && lum > 0.8f)) t.onSurface else solid
    }

    /** Words and icons on [background]: the theme's own pairs, else dark or white by its lightness. */
    private fun onColour(background: Int): Int = when (background) {
        t.accent -> t.onAccent
        t.surface, t.surfaceTonal -> t.onSurface
        t.accentChip -> t.onAccentChip
        else -> if (isLight(background)) DARK_ON_LIGHT else Color.WHITE
    }

    /** The pressed overlay on a button whose words are [fg]: 8% on the cards' colours, 12% on others. */
    private fun pressedOn(fg: Int): Int = if (fg == t.onSurface) t.pressed else (fg and 0x00FFFFFF) or 0x1F000000

    /** A hairline between rows. */
    private fun divider(): Int = (t.onSurface and 0x00FFFFFF) or 0x1F000000

    /** Backspace and the numbers key: a step away from the letter keys. */
    private fun specialKey(): Int = if (t.night) 0xFF3A3A3F.toInt() else 0xFFDCD8D2.toInt()

    private fun contains(outer: PixelRect, inner: PixelRect): Boolean =
        inner.left >= outer.left && inner.right <= outer.right && inner.top >= outer.top && inner.bottom <= outer.bottom

    /** The search card's box: the search glyph and "Search Vela Maps", a tap opens the app's search. */
    private fun drawSearchAction(canvas: Canvas, l: TemplateLayout, slot: ButtonSlot, hint: String?, pressed: TemplateTarget?) {
        val r = rectOf(slot.rect)
        val radius = r.height() / 2f
        fill.color = t.surfaceTonal
        canvas.drawRoundRect(r, radius, radius, fill)
        if (pressed == TemplateTarget.Button(slot.action)) {
            fill.color = t.pressed
            canvas.drawRoundRect(r, radius, radius, fill)
        }
        val iconSize = l.px(24f)
        val iconX = r.left + l.px(18f) + iconSize / 2f
        drawGlyph(canvas, Glyph.SEARCH, iconX, r.centerY(), iconSize, t.onSurfaceVariant)
        text.typeface = medium
        text.textSize = l.px(19f)
        text.color = t.onSurfaceVariant
        drawLine(canvas, hint ?: "Search", iconX + iconSize / 2f + l.px(12f), r.right - l.px(16f), r.top, r.height(), center = false)
    }

    /** A chip in the search card: tonal, with the action's icon and (when there's room) its title. */
    private fun drawChip(canvas: Canvas, l: TemplateLayout, slot: ButtonSlot, pressed: TemplateTarget?) {
        val action = slot.action
        val r = rectOf(slot.rect)
        val radius = r.height() / 2f
        val alpha = if (action.enabled) 255 else DISABLED_ALPHA
        fill.color = action.background ?: if (action.primary) t.accent else t.surfaceTonal
        fill.alpha = alpha
        canvas.drawRoundRect(r, radius, radius, fill)
        fill.alpha = 255
        val onColor = onColour(action.background ?: if (action.primary) t.accent else t.surfaceTonal)
        if (pressed == TemplateTarget.Button(action)) {
            fill.color = pressedOn(onColor)
            canvas.drawRoundRect(r, radius, radius, fill)
        }
        val iconSize = l.px(TemplateLayout.CHIP_ICON_DP)
        val title = action.title
        if (!slot.showTitle || title.isNullOrEmpty()) {
            drawActionIcon(canvas, action, r.centerX(), r.centerY(), l.px(22f), onColor, alpha)
            return
        }
        text.typeface = medium
        text.textSize = l.px(TemplateLayout.CHIP_TEXT_DP)
        text.color = onColor
        text.alpha = alpha
        val iconSpace = if (action.icon != null) iconSize + l.px(TemplateLayout.CHIP_ICON_GAP_DP) else 0f
        val pad = l.px(TemplateLayout.CHIP_PADDING_DP)
        val shown = TextUtils.ellipsize(title, text, max(r.width() - 2 * pad - iconSpace, 0f), TextUtils.TruncateAt.END).toString()
        var x = r.centerX() - (iconSpace + text.measureText(shown)) / 2f
        if (action.icon != null) {
            drawActionIcon(canvas, action, x + iconSize / 2f, r.centerY(), iconSize, onColor, alpha)
            x += iconSpace
        }
        canvas.drawText(shown, x, baseline(r.top, r.height()), text)
        text.alpha = 255
    }

    /** A button inside a pill card (the map buttons): just its icon, and a round highlight when pressed. */
    private fun drawPillButton(canvas: Canvas, l: TemplateLayout, slot: ButtonSlot, pressed: TemplateTarget?) {
        val action = slot.action
        val r = rectOf(slot.rect)
        if (pressed == TemplateTarget.Button(action)) {
            fill.color = t.pressed
            canvas.drawCircle(r.centerX(), r.centerY(), min(r.width(), r.height()) / 2f, fill)
        }
        val alpha = if (action.enabled) 255 else DISABLED_ALPHA
        drawActionIcon(canvas, action, r.centerX(), r.centerY(), l.px(26f), t.onSurface, alpha)
    }

    private fun drawHeader(canvas: Canvas, f: TemplateFrame, h: HeaderSlots) {
        val l = f.layout
        h.start?.let { drawHeaderButton(canvas, l, it, f.pressed) }
        for (slot in h.end) drawHeaderButton(canvas, l, slot, f.pressed)
        val title = f.screen.header?.title
        val area = h.title
        if (title != null && area != null) {
            text.typeface = medium
            text.textSize = l.px(if (f.layout.card != null) 20f else TemplateLayout.HEADER_TEXT_DP)
            text.color = t.onSurface
            drawLine(canvas, title, area.left.toFloat(), area.right.toFloat(), area.top.toFloat(), area.height.toFloat(), center = false)
        }
    }

    /** A header button: a glyph or icon with no background, unless pressed or titled. */
    private fun drawHeaderButton(canvas: Canvas, l: TemplateLayout, slot: ButtonSlot, pressed: TemplateTarget?) {
        val r = rectOf(slot.rect)
        val isPressed = pressed == TemplateTarget.Button(slot.action)
        if (slot.showTitle) {
            drawPill(canvas, l, slot, background = t.surfaceTonal, isPressed = isPressed, shadow = false)
            return
        }
        if (isPressed) {
            fill.color = t.pressed
            canvas.drawCircle(r.centerX(), r.centerY(), r.width() / 2f, fill)
        }
        drawActionIcon(canvas, slot.action, r.centerX(), r.centerY(), l.px(if (slot.action.kind == ActionKind.APP_ICON) 32f else 24f), t.onSurface)
    }

    private fun drawSearchBox(canvas: Canvas, f: TemplateFrame, box: PixelRect) {
        val l = f.layout
        val r = rectOf(box)
        val radius = r.height() / 2f
        fill.color = t.surfaceTonal
        canvas.drawRoundRect(r, radius, radius, fill)
        if (f.pressed == TemplateTarget.SearchBox) {
            fill.color = t.pressed
            canvas.drawRoundRect(r, radius, radius, fill)
        }
        val iconSize = l.px(24f)
        val iconX = r.left + l.px(14f) + iconSize / 2f
        drawGlyph(canvas, Glyph.SEARCH, iconX, r.centerY(), iconSize, t.onSurfaceVariant)
        val left = iconX + iconSize / 2f + l.px(10f)
        val right = r.right - l.px(16f)
        text.typeface = Typeface.DEFAULT
        text.textSize = l.px(20f)
        val query = f.state.query
        if (query.isEmpty()) {
            text.color = t.onSurfaceVariant
            val hint = f.screen.search?.hint ?: "Search"
            drawLine(canvas, hint, left, right, r.top, r.height(), center = false)
        } else {
            text.color = t.onSurface
            // Long queries show their end, where the driver is typing.
            val width = right - left - l.px(4f)
            val shown = if (text.measureText(query) <= width) {
                query
            } else {
                TextUtils.ellipsize(query.reversed(), text, width, TextUtils.TruncateAt.END).toString().reversed()
            }
            drawLine(canvas, shown, left, right, r.top, r.height(), center = false)
        }
        if (f.state.keyboard) {
            val caretX = left + if (query.isEmpty()) 0f else min(text.measureText(query), right - left - l.px(4f))
            fill.color = t.onSurface
            canvas.drawRect(caretX + l.px(1f), r.top + r.height() * 0.25f, caretX + l.px(3f), r.bottom - r.height() * 0.25f, fill)
        }
    }

    /** The rows, the message, the empty-list text or the loading spinner. */
    private fun drawContent(canvas: Canvas, f: TemplateFrame, area: PixelRect) {
        val l = f.layout
        val screen = f.screen
        if (screen.loading) {
            drawLoading(canvas, l, area)
            return
        }
        screen.message?.let {
            drawMessage(canvas, l, it, area)
            return
        }
        val list = screen.list ?: return
        if (l.rows.isEmpty()) {
            val empty = list.empty ?: return
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(18f)
            text.color = t.onSurfaceVariant
            drawWrapped(canvas, empty, area, l.px(18f), maxLines = 3)
            return
        }
        canvas.save()
        canvas.clipRect(rectOf(area))
        val last = l.rows.lastOrNull()
        for (slot in l.rows) {
            if (slot.rect.bottom <= area.top || slot.rect.top >= area.bottom) continue
            if (TemplateLayout.isRouteRow(list, slot.row)) {
                drawRouteRow(canvas, f, slot)
            } else {
                drawRow(canvas, f, list, slot, divider = slot !== last && !slot.row.section)
            }
        }
        canvas.restore()
        if (l.maxScroll > 0) drawScrollbar(canvas, l, area)
    }

    private fun drawRow(canvas: Canvas, f: TemplateFrame, list: ScreenList, slot: RowSlot, divider: Boolean) {
        val l = f.layout
        val row = slot.row
        val r = rectOf(slot.rect)
        val pad = l.px(TemplateLayout.ROW_PADDING_DP)
        if (row.section) {
            text.typeface = medium
            text.textSize = l.px(14f)
            text.color = t.onSurfaceVariant
            drawLine(canvas, row.title, r.left + pad, r.right - pad, r.top + r.height() * 0.35f, r.height() * 0.65f, center = false)
            return
        }
        val selected = list.selectable && l.selected == row.index
        // Rows are tonal blocks inset in the card when chosen or pressed, as in the design's lists.
        val inset = l.px(6f)
        rect.set(r.left + inset, r.top + inset / 2f, r.right - inset, r.bottom - inset / 2f)
        val corner = l.px(20f)
        if (selected) {
            fill.color = t.surfaceTonal
            canvas.drawRoundRect(rect, corner, corner, fill)
        }
        if (f.pressed == TemplateTarget.Row(row)) {
            fill.color = if (selected) t.pressed else t.surfaceTonal
            canvas.drawRoundRect(rect, corner, corner, fill)
        }
        val alpha = if (row.enabled) 255 else DISABLED_ALPHA

        var left = r.left + pad
        if (TemplateLayout.hasImage(row)) {
            val size = l.px(TemplateLayout.imageDp(row.imageSize))
            val cx = left + size / 2f
            val image = row.image
            if (image != null) {
                val tint = when {
                    image.tint != null -> readable(image.tint)
                    row.tintImage -> t.onSurface
                    else -> null
                }
                drawImage(canvas, image.drawable, cx, r.centerY(), size, tint, alpha, tintIfDark = false)
            } else {
                row.marker?.let { drawMarker(canvas, l, it, cx, r.centerY(), size) }
            }
            left += size + l.px(TemplateLayout.IMAGE_GAP_DP)
        }

        // The end: a toggle, a number, or a chevron for a row that opens another list.
        var right = r.right - pad
        val toggle = row.toggle
        when {
            toggle != null -> {
                val w = l.px(TOGGLE_WIDTH_DP)
                drawToggle(canvas, l, toggle, right - w, r.centerY(), alpha)
                right -= w + l.px(12f)
            }
            row.decoration != null -> {
                text.typeface = medium
                text.textSize = l.px(16f)
                text.color = t.onSurfaceVariant
                val label = row.decoration.toString()
                val w = text.measureText(label)
                canvas.drawText(label, right - w, baseline(r.top, r.height()), text)
                right -= w + l.px(12f)
            }
            row.browsable -> {
                val size = l.px(24f)
                drawGlyph(canvas, Glyph.CHEVRON, right - size / 2f, r.centerY(), size, t.onSurfaceVariant, alpha)
                right -= size + l.px(8f)
            }
        }

        val titleLine = l.px(TemplateLayout.ROW_TITLE_LINE_DP)
        val textLine = l.px(TemplateLayout.ROW_TEXT_LINE_DP)
        val texts = row.texts.take(TemplateLayout.MAX_ROW_TEXTS)
        var y = r.top + (r.height() - titleLine - texts.size * textLine) / 2f
        text.typeface = medium
        text.textSize = l.px(TemplateLayout.ROW_TITLE_TEXT_DP)
        text.color = t.onSurface
        text.alpha = alpha
        drawLine(canvas, row.title, left, right, y, titleLine, center = false)
        y += titleLine
        text.typeface = Typeface.DEFAULT
        text.textSize = l.px(TemplateLayout.ROW_TEXT_DP)
        text.color = t.onSurfaceVariant
        text.alpha = alpha
        for (line in texts) {
            drawLine(canvas, line, left, right, y, textLine, center = false)
            y += textLine
        }
        text.alpha = 255

        if (divider && !selected) {
            fill.color = divider()
            canvas.drawRect(r.left + pad, r.bottom - l.px(1f), r.right - pad, r.bottom, fill)
        }
    }

    /**
     * A route choice, as Google Maps draws one: a bar in the route's colour
     * on the map (blue when chosen, grey otherwise), the time large, and the
     * distance and road under it. The chosen route sits in an outlined
     * highlight.
     */
    private fun drawRouteRow(canvas: Canvas, f: TemplateFrame, slot: RowSlot) {
        val l = f.layout
        val row = slot.row
        val route = row.route ?: return
        val r = rectOf(slot.rect)
        val selected = l.selected == row.index
        val inset = l.px(6f)
        rect.set(r.left + inset, r.top + inset / 2f, r.right - inset, r.bottom - inset / 2f)
        val corner = l.px(20f)
        if (selected) {
            fill.color = t.surfaceTonal
            canvas.drawRoundRect(rect, corner, corner, fill)
            stroke.color = t.onSurfaceVariant
            stroke.strokeWidth = l.px(2f)
            val half = stroke.strokeWidth / 2f
            rect.inset(half, half)
            canvas.drawRoundRect(rect, corner - half, corner - half, stroke)
            rect.inset(-half, -half)
        }
        if (f.pressed == TemplateTarget.Row(row)) {
            fill.color = if (selected) t.pressed else t.surfaceTonal
            canvas.drawRoundRect(rect, corner, corner, fill)
        }
        val alpha = if (row.enabled) 255 else DISABLED_ALPHA

        // The route's colour on the map.
        val barWidth = l.px(6f)
        val barLeft = rect.left + l.px(12f)
        val barHeight = rect.height() * 0.6f
        fill.color = if (selected) ROUTE else ROUTE_OTHER
        fill.alpha = alpha
        val bar = RectF(barLeft, r.centerY() - barHeight / 2f, barLeft + barWidth, r.centerY() + barHeight / 2f)
        canvas.drawRoundRect(bar, barWidth / 2f, barWidth / 2f, fill)
        fill.alpha = 255

        val left = bar.right + l.px(14f)
        val right = rect.right - l.px(12f)
        val titleLine = l.px(TemplateLayout.ROW_TITLE_LINE_DP)
        val textLine = l.px(TemplateLayout.ROW_TEXT_LINE_DP)
        val detail = route.detail(skip = f.screen.header?.title)
        var y = r.top + (r.height() - titleLine - (if (detail.isEmpty()) 0f else textLine)) / 2f
        text.typeface = BOLD
        text.textSize = l.px(ROUTE_TIME_DP)
        // The chosen route's time in the accent, as the design's ETA.
        text.color = if (selected) t.accent else t.onSurface
        text.alpha = alpha
        drawLine(canvas, route.headline, left, right, y, titleLine, center = false)
        y += titleLine
        if (detail.isNotEmpty()) {
            text.typeface = Typeface.DEFAULT
            text.textSize = l.px(TemplateLayout.ROW_TEXT_DP)
            text.color = t.onSurfaceVariant
            text.alpha = alpha
            drawLine(canvas, detail, left, right, y, textLine, center = false)
        }
        text.alpha = 255
    }

    private fun drawToggle(canvas: Canvas, l: TemplateLayout, toggle: ScreenToggle, left: Float, cy: Float, alpha: Int) {
        val w = l.px(TOGGLE_WIDTH_DP)
        val h = l.px(24f)
        rect.set(left, cy - h / 2f, left + w, cy + h / 2f)
        // A Material 3 switch: the accent track and a light knob when on, a tonal track when off.
        fill.color = if (toggle.checked) t.accent else t.surfaceTonal
        fill.alpha = alpha
        canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
        if (!toggle.checked) {
            stroke.color = t.onSurfaceVariant
            stroke.strokeWidth = l.px(1.5f)
            val half = stroke.strokeWidth / 2f
            canvas.drawRoundRect(rect.left + half, rect.top + half, rect.right - half, rect.bottom - half, h / 2f, h / 2f, stroke)
        }
        val knob = if (toggle.checked) h * 0.8f else h * 0.6f
        val knobX = if (toggle.checked) rect.right - h / 2f else rect.left + h / 2f
        fill.color = if (toggle.checked) t.onAccent else t.onSurfaceVariant
        fill.alpha = alpha
        canvas.drawCircle(knobX, cy, knob / 2f, fill)
        fill.alpha = 255
    }

    private fun drawMarker(canvas: Canvas, l: TemplateLayout, label: String, cx: Float, cy: Float, size: Float) {
        // Like the design's Home and Work icons: the accent chip colours.
        fill.color = t.accentChip
        canvas.drawCircle(cx, cy, size / 2f, fill)
        text.typeface = BOLD
        text.textSize = l.px(16f)
        text.color = t.onAccentChip
        val shown = TextUtils.ellipsize(label, text, size * 0.8f, TextUtils.TruncateAt.END).toString()
        canvas.drawText(shown, cx - text.measureText(shown) / 2f, baseline(cy - size / 2f, size), text)
    }

    private fun drawMessage(canvas: Canvas, l: TemplateLayout, message: ScreenMessage, area: PixelRect) {
        val pad = l.px(24f)
        var top = area.top + pad
        val icon = message.icon
        if (icon != null) {
            val size = l.px(64f)
            drawImage(canvas, icon.drawable, area.left + area.width / 2f, top + size / 2f, size, icon.tint?.let { readable(it) }, 255, tintIfDark = true)
            top += size + l.px(16f)
        }
        text.typeface = Typeface.DEFAULT
        text.textSize = l.px(20f)
        text.color = t.onSurface
        val width = min(area.width - 2 * pad, l.px(560f)).toInt()
        if (width <= 0) return
        val maxLines = ((area.bottom - top) / l.px(26f)).toInt().coerceAtLeast(1)
        val layout = staticLayout(message.text, width, maxLines, Layout.Alignment.ALIGN_CENTER)
        val blockTop = if (icon == null) area.top + max(pad, (area.height - layout.height) / 2f) else top
        canvas.save()
        canvas.translate(area.left + (area.width - width) / 2f, blockTop)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun drawLoading(canvas: Canvas, l: TemplateLayout, area: PixelRect) {
        val cx = area.left + area.width / 2f
        val cy = area.top + area.height / 2f - l.px(12f)
        val radius = l.px(16f)
        stroke.color = t.onSurfaceVariant
        stroke.strokeWidth = l.px(4f)
        stroke.strokeCap = Paint.Cap.ROUND
        rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawArc(rect, -90f, 270f, false, stroke)
        text.typeface = Typeface.DEFAULT
        text.textSize = l.px(16f)
        text.color = t.onSurfaceVariant
        drawLine(canvas, "Loading…", area.left.toFloat(), area.right.toFloat(), cy + radius + l.px(8f), l.px(24f), center = true)
    }

    private fun drawScrollbar(canvas: Canvas, l: TemplateLayout, area: PixelRect) {
        val total = area.height + l.maxScroll
        val thumb = max(area.height.toFloat() * area.height / total, l.px(24f))
        val top = area.top + (area.height - thumb) * l.scroll / l.maxScroll.toFloat()
        val w = l.px(4f)
        rect.set(area.right - w - l.px(3f), top, area.right - l.px(3f), top + thumb)
        fill.color = (t.onSurfaceVariant and 0x00FFFFFF) or 0x73000000
        canvas.drawRoundRect(rect, w / 2f, w / 2f, fill)
    }

    /** A button under a list or message: the primary one (Go) in the accent, others tonal or the app's colour. */
    private fun drawBottomButton(canvas: Canvas, l: TemplateLayout, slot: ButtonSlot, pressed: TemplateTarget?) {
        val action = slot.action
        val background = action.background ?: if (action.primary) t.accent else t.surfaceTonal
        drawPill(canvas, l, slot, background, pressed == TemplateTarget.Button(action), shadow = false)
    }

    /** A strip button over the map while navigating: a widget pill with its icon or title. */
    private fun drawMapButton(canvas: Canvas, l: TemplateLayout, slot: ButtonSlot, pressed: TemplateTarget?) {
        val action = slot.action
        val background = action.background ?: if (action.primary) t.accent else t.surface
        drawPill(canvas, l, slot, background, pressed == TemplateTarget.Button(action), shadow = true)
    }

    private fun drawPill(canvas: Canvas, l: TemplateLayout, slot: ButtonSlot, background: Int, isPressed: Boolean, shadow: Boolean) {
        val action = slot.action
        val r = rectOf(slot.rect)
        val radius = r.height() / 2f
        val alpha = if (action.enabled) 255 else DISABLED_ALPHA
        if (shadow && background == t.surface) {
            cards.draw(canvas, r, radius, t, l.density * l.scale)
        } else {
            fill.color = background
            fill.alpha = alpha * Color.alpha(background) / 255
            canvas.drawRoundRect(r, radius, radius, fill)
            fill.alpha = 255
        }
        val onColor = onColour(background)
        if (isPressed) {
            fill.color = pressedOn(onColor)
            canvas.drawRoundRect(r, radius, radius, fill)
        }
        val iconSize = l.px(TemplateLayout.PILL_ICON_DP)
        val title = action.title
        if (!slot.showTitle || title.isNullOrEmpty()) {
            drawActionIcon(canvas, action, r.centerX(), r.centerY(), iconSize, onColor, alpha)
            return
        }
        text.typeface = medium
        text.textSize = l.px(TemplateLayout.PILL_TEXT_DP)
        text.color = onColor
        text.alpha = alpha
        val arrow = action.navigate && action.icon == null
        val hasIcon = action.icon != null || arrow
        val iconSpace = if (hasIcon) iconSize + l.px(TemplateLayout.PILL_ICON_GAP_DP) else 0f
        val pad = l.px(TemplateLayout.PILL_PADDING_DP)
        val available = r.width() - 2 * pad - iconSpace
        val shown = TextUtils.ellipsize(title, text, max(available, 0f), TextUtils.TruncateAt.END).toString()
        val contentWidth = iconSpace + text.measureText(shown)
        var x = r.centerX() - contentWidth / 2f
        if (arrow) {
            drawGlyph(canvas, Glyph.NAVIGATE, x + iconSize / 2f, r.centerY(), iconSize, onColor, alpha)
            x += iconSpace
        } else if (hasIcon) {
            drawActionIcon(canvas, action, x + iconSize / 2f, r.centerY(), iconSize, onColor, alpha)
            x += iconSpace
        }
        canvas.drawText(shown, x, baseline(r.top, r.height()), text)
        text.alpha = 255
    }

    /** The action's icon, or rustauto's glyph for back and the like. */
    private fun drawActionIcon(
        canvas: Canvas,
        action: ScreenAction,
        cx: Float,
        cy: Float,
        size: Float,
        color: Int,
        alpha: Int = 255,
    ) {
        val icon = action.icon
        when {
            icon != null -> {
                val tint = when {
                    action.kind == ActionKind.APP_ICON -> null
                    icon.tint != null -> readable(icon.tint)
                    else -> color
                }
                drawImage(canvas, icon.drawable, cx, cy, size, tint, alpha, tintIfDark = action.kind != ActionKind.APP_ICON)
            }
            action.kind == ActionKind.BACK -> drawGlyph(canvas, Glyph.BACK, cx, cy, size, color, alpha)
            action.kind == ActionKind.PAN -> drawGlyph(canvas, Glyph.PAN, cx, cy, size, color, alpha)
            action.kind == ActionKind.APP_ICON -> {
                fill.color = t.accentChip
                canvas.drawCircle(cx, cy, size / 2f, fill)
            }
        }
    }

    private fun drawKeyboard(canvas: Canvas, f: TemplateFrame, area: PixelRect) {
        val l = f.layout
        // The keys sit on the panel card itself.
        val corner = l.px(12f)
        for (key in l.keys) {
            val r = rectOf(key.rect)
            val background = when (key.key) {
                Key.Search -> t.accent
                Key.Backspace, Key.Mode -> specialKey()
                else -> t.surfaceTonal
            }
            fill.color = background
            canvas.drawRoundRect(r, corner, corner, fill)
            val onColor = if (key.key == Key.Search) t.onAccent else t.onSurface
            if (f.pressed == TemplateTarget.KeyTarget(key.key)) {
                fill.color = pressedOn(onColor)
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
                    text.color = t.onSurfaceVariant
                    drawLine(canvas, "space", r.left, r.right, r.top, r.height(), center = true)
                }
                Key.Mode -> {
                    text.typeface = medium
                    text.textSize = min(l.px(16f), r.height() * 0.4f)
                    text.color = onColor
                    drawLine(canvas, if (f.state.numbers) "ABC" else "?123", r.left, r.right, r.top, r.height(), center = true)
                }
            }
        }
    }

    private fun drawToast(canvas: Canvas, l: TemplateLayout, area: PixelRect, value: String) {
        val r = rectOf(area)
        val radius = r.height() / 2f
        // Inverse colours, as Material's snackbar.
        cards.shadow(canvas, r, radius, t, l.density * l.scale)
        fill.color = t.onSurface
        canvas.drawRoundRect(r, radius, radius, fill)
        text.typeface = Typeface.DEFAULT
        text.textSize = l.px(TemplateLayout.TOAST_TEXT_DP)
        text.color = t.surface or 0xFF000000.toInt()
        val pad = l.px(TemplateLayout.TOAST_PADDING_DP)
        drawLine(canvas, value, r.left + pad, r.right - pad, r.top, r.height(), center = true)
    }

    /**
     * Draws [drawable] fitted in a [size] square centred on ([cx], [cy]).
     * With [tint], it's drawn in that one colour. With [tintIfDark], a dark,
     * colourless image (a black icon meant to be tinted) is drawn in the
     * theme's text colour.
     */
    private fun drawImage(
        canvas: Canvas,
        drawable: Drawable,
        cx: Float,
        cy: Float,
        size: Float,
        tint: Int?,
        alpha: Int,
        tintIfDark: Boolean,
    ) {
        val icon = icons.get(drawable, size.roundToInt()) ?: return
        val colour = tint ?: if (tintIfDark && icon.darkAndColourless) t.onSurface else null
        imagePaint.colorFilter = colour?.let { PorterDuffColorFilter(it, PorterDuff.Mode.SRC_IN) }
        imagePaint.alpha = alpha
        canvas.drawBitmap(icon.bitmap, cx - icon.bitmap.width / 2f, cy - icon.bitmap.height / 2f, imagePaint)
        imagePaint.alpha = 255
        imagePaint.colorFilter = null
    }

    private fun drawGlyph(canvas: Canvas, glyph: Glyph, cx: Float, cy: Float, size: Float, color: Int, alpha: Int = 255) {
        val scale = size / GLYPH_UNITS
        canvas.save()
        canvas.translate(cx - size / 2f, cy - size / 2f)
        canvas.scale(scale, scale)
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

    /** Wrapped, centred text in [area], vertically centred. */
    private fun drawWrapped(canvas: Canvas, value: String, area: PixelRect, pad: Float, maxLines: Int) {
        val width = (area.width - 2 * pad).toInt()
        if (width <= 0) return
        val layout = staticLayout(value, width, maxLines, Layout.Alignment.ALIGN_CENTER)
        canvas.save()
        canvas.translate(area.left + pad, area.top + max(pad, (area.height - layout.height) / 2f))
        layout.draw(canvas)
        canvas.restore()
    }

    private fun staticLayout(value: String, width: Int, maxLines: Int, alignment: Layout.Alignment): StaticLayout =
        StaticLayout.Builder.obtain(value, 0, value.length, text, width)
            .setAlignment(alignment)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

    private fun baseline(top: Float, height: Float): Float {
        val metrics = text.fontMetrics
        return top + (height - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
    }

    private fun rectOf(r: PixelRect) = RectF(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())

    /** The app's images drawn into bitmaps once per size, so scrolling doesn't redraw every icon. GL thread. */
    private class IconCache {
        class Entry(val bitmap: Bitmap, val darkAndColourless: Boolean)

        private class Key(val drawable: Drawable, val size: Int) {
            override fun equals(other: Any?): Boolean = other is Key && other.drawable === drawable && other.size == size
            override fun hashCode(): Int = System.identityHashCode(drawable) * 31 + size
        }

        private val entries = object : LinkedHashMap<Key, Entry>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>?): Boolean = size > MAX_ICONS
        }

        fun get(drawable: Drawable, size: Int): Entry? {
            if (size <= 0 || size > MAX_IMAGE_PX) return null
            val key = Key(drawable, size)
            entries[key]?.let { return it }
            val iw = drawable.intrinsicWidth
            val ih = drawable.intrinsicHeight
            val scale = if (iw > 0 && ih > 0) min(size.toFloat() / iw, size.toFloat() / ih) else 1f
            val w = (if (iw > 0) iw * scale else size.toFloat()).roundToInt().coerceAtLeast(1)
            val h = (if (ih > 0) ih * scale else size.toFloat()).roundToInt().coerceAtLeast(1)
            val bitmap = try {
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                    drawable.setBounds(0, 0, w, h)
                    drawable.draw(Canvas(bmp))
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "couldn't draw the app's image", e)
                return null
            }
            return Entry(bitmap, isDarkAndColourless(bitmap)).also { entries[key] = it }
        }
    }

    /** rustauto's own 24-unit glyphs (Material shapes). */
    private enum class Glyph(data: String) {
        BACK("M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z"),
        CHEVRON("M10 6L8.59 7.41 13.17 12l-4.58 4.59L10 18l6-6z"),
        SEARCH(
            "M15.5 14h-.79l-.28-.27C15.41 12.59 16 11.11 16 9.5 16 5.91 13.09 3 9.5 3S3 5.91 3 9.5 5.91 16 9.5 16" +
                "c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5z" +
                "M9.5 14C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z",
        ),
        BACKSPACE(
            "M22 3H7c-0.69 0-1.23 0.35-1.59 0.88L0 12l5.41 8.11c0.36 0.53 0.9 0.89 1.59 0.89h15c1.1 0 2-0.9 2-2V5c0-1.1-0.9-2-2-2z" +
                "M22 19H7.07L2.4 12l4.66-7H22v14z" +
                "M10.41 17L14 13.41 17.59 17 19 15.59 15.41 12 19 8.41 17.59 7 14 10.59 10.41 7 9 8.41 12.59 12 9 15.59z",
        ),
        PAN("M10 9h4V6h3l-5-5-5 5h3v3zm-1 1H6V7l-5 5 5 5v-3h3v-4zm14 2l-5-5v3h-3v4h3v3l5-5zm-9 3h-4v3H7l5 5 5-5h-3v-3z"),

        /** Material's navigation arrow, for Go. */
        NAVIGATE("M12 2L4.5 20.29l.71.71L12 18l6.79 3 .71-.71z"),
        ;

        val path: Path = PathParser.createPathFromPathData(data).apply { fillType = Path.FillType.EVEN_ODD }
    }

    private companion object {
        const val TAG = "rustauto"
        const val GLYPH_UNITS = 24f
        const val CORNER_DP = 28f
        const val TOGGLE_WIDTH_DP = 44f
        const val ROUTE_TIME_DP = 22f
        const val DISABLED_ALPHA = 100
        const val MAX_ICONS = 48
        const val MAX_IMAGE_PX = 1024

        val BOLD: Typeface = Typeface.create(Typeface.DEFAULT, 700, false)

        /** The colours of Google Maps' routes on the map: blue for the chosen one, grey for the others. */
        val ROUTE = Color.rgb(66, 133, 244)
        val ROUTE_OTHER = Color.rgb(128, 134, 139)
        val DARK_ON_LIGHT = Color.rgb(26, 26, 28)

        fun luminance(color: Int): Float =
            (0.2126f * Color.red(color) + 0.7152f * Color.green(color) + 0.0722f * Color.blue(color)) / 255f

        fun isLight(color: Int): Boolean = luminance(color) > 0.6f

        /** True for an image whose visible pixels are dark and grey, like an untinted black icon. */
        fun isDarkAndColourless(bitmap: Bitmap): Boolean {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            var count = 0
            var lum = 0f
            var chroma = 0f
            for (p in pixels) {
                if (Color.alpha(p) < 128) continue
                count++
                lum += luminance(p)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                chroma += (max(r, max(g, b)) - min(r, min(g, b))) / 255f
            }
            if (count == 0) return false
            return lum / count < 0.35f && chroma / count < 0.15f
        }
    }
}
