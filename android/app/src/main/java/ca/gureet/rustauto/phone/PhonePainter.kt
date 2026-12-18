package ca.gureet.rustauto.phone

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import androidx.core.graphics.PathParser
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.WidgetCards
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/** One row of the recents or contacts list, already worded. */
data class PhoneRow(val title: String, val subtitle: String, val missed: Boolean = false)

/** Everything the painter needs for one frame. */
data class PhoneFrame(
    val layout: PhoneLayout,
    val theme: CarTheme,
    val pressed: PhoneTarget?,
    val rows: List<PhoneRow> = emptyList(),
    /** Shown in the list's place when it has no rows (no permission, or nothing there). */
    val empty: String? = null,
    val typed: String = "",
    val callTitle: String = "",
    val callSubtitle: String = "",
    val muted: Boolean = false,
)

/** Paints the phone screen ([PhoneLayout]) into its layer. GL thread, except [show]. */
class PhonePainter : CanvasLayer.Painter {
    private val frame = AtomicReference<PhoneFrame?>(null)
    private val painted = AtomicReference<PhoneFrame?>(null)
    private val cards = WidgetCards()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val medium = Typeface.create(Typeface.DEFAULT, 500, false)
    private val rect = RectF()

    fun show(next: PhoneFrame?) {
        frame.set(next)
    }

    override fun needsPaint(): Boolean = painted.get() != frame.get()

    override fun paint(canvas: Canvas) {
        val current = frame.get()
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (current != null) {
            try {
                paintFrame(canvas, current)
            } catch (e: RuntimeException) {
                Log.w("rustauto", "phone screen paint failed", e)
            }
        }
        painted.set(current)
    }

    private fun paintFrame(canvas: Canvas, f: PhoneFrame) {
        val l = f.layout
        val t = f.theme
        cards.draw(canvas, rectOf(l.area), l.px(CORNER_DP), t, l.px(1f))
        text.typeface = medium
        when (val view = l.view) {
            is PhoneView.Browse -> {
                for (hit in l.hits) {
                    val tab = (hit.target as? PhoneTarget.Tab)?.tab ?: continue
                    val selected = tab == view.tab
                    if (selected || f.pressed == hit.target) {
                        fill.color = if (selected) t.surfaceTonal else t.pressed
                        rect.set(rectOf(inset(hit.rect, l.px(4f).toInt())))
                        canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, fill)
                    }
                    text.color = if (selected) t.onSurface else t.onSurfaceVariant
                    text.textSize = l.px(20f)
                    drawLine(canvas, TAB_LABELS.getValue(tab), hit.rect, center = true)
                }
                l.list?.let { drawList(canvas, f, it) }
                l.number?.let { drawKeypad(canvas, f, it) }
            }
            is PhoneView.InCall -> drawCall(canvas, f, view)
        }
    }

    private fun drawList(canvas: Canvas, f: PhoneFrame, list: PixelRect) {
        val l = f.layout
        val t = f.theme
        if (f.rows.isEmpty()) {
            text.color = t.onSurfaceVariant
            text.textSize = l.px(18f)
            drawLine(canvas, f.empty.orEmpty(), list, center = true)
            return
        }
        canvas.save()
        canvas.clipRect(rectOf(list))
        val pad = l.px(16f)
        for (hit in l.hits) {
            val index = (hit.target as? PhoneTarget.Row)?.index ?: continue
            val row = f.rows.getOrNull(index) ?: continue
            val r = hit.rect
            if (f.pressed == hit.target) {
                fill.color = t.pressed
                canvas.drawRect(rectOf(r), fill)
            }
            text.color = if (row.missed) t.error else t.onSurface
            text.textSize = l.px(20f)
            val half = r.height / 2
            drawLine(canvas, row.title, PixelRect((r.left + pad).toInt(), r.top + half / 4, (r.width - 2 * pad).toInt(), half), center = false)
            text.color = t.onSurfaceVariant
            text.textSize = l.px(15f)
            drawLine(canvas, row.subtitle, PixelRect((r.left + pad).toInt(), r.top + half, (r.width - 2 * pad).toInt(), half * 3 / 4), center = false)
            fill.color = t.outline
            canvas.drawRect(r.left + pad, r.bottom - l.px(1f), r.right - pad, r.bottom.toFloat(), fill)
        }
        canvas.restore()
    }

    private fun drawKeypad(canvas: Canvas, f: PhoneFrame, number: PixelRect) {
        val l = f.layout
        val t = f.theme
        if (number.height > 0) {
            text.color = t.onSurface
            text.textSize = l.px(34f)
            val backspace = l.rectOf(PhoneTarget.Backspace)
            val right = backspace?.left ?: number.right
            // The end of a long number matters most: show its last digits.
            val shown = TextUtils.ellipsize(f.typed, text, (right - number.left).toFloat(), TextUtils.TruncateAt.START).toString()
            drawLine(canvas, shown, PixelRect(number.left, number.top, right - number.left, number.height), center = true)
            if (backspace != null && f.typed.isNotEmpty()) {
                pressedCircle(canvas, f, PhoneTarget.Backspace, backspace)
                drawIcon(canvas, Icon.BACKSPACE, backspace, l.px(28f), t.onSurfaceVariant)
            }
        }
        for (hit in l.hits) {
            val digit = (hit.target as? PhoneTarget.Digit)?.char ?: continue
            val r = hit.rect
            fill.color = t.surfaceTonal
            canvas.drawCircle(r.left + r.width / 2f, r.top + r.height / 2f, min(r.width, r.height) / 2f, fill)
            pressedCircle(canvas, f, hit.target, r)
            text.color = t.onSurface
            text.textSize = min(r.height * 0.42f, l.px(30f))
            drawLine(canvas, digit.toString(), r, center = true)
        }
        l.rectOf(PhoneTarget.Dial)?.let { button(canvas, f, PhoneTarget.Dial, it, GREEN, Icon.CALL, Color.WHITE) }
    }

    private fun drawCall(canvas: Canvas, f: PhoneFrame, view: PhoneView.InCall) {
        val l = f.layout
        val t = f.theme
        val caller = l.caller ?: return
        if (view.keypad && !view.ringing) {
            text.color = t.onSurface
            text.textSize = l.px(22f)
            drawLine(canvas, f.callTitle + "  ·  " + f.callSubtitle, caller, center = true)
            drawKeypad(canvas, f, PixelRect(caller.left, caller.top, caller.width, 0))
        } else {
            val titleHeight = l.px(48f).toInt()
            val top = caller.top + (caller.height - titleHeight - l.px(32f).toInt()) / 2
            text.color = t.onSurface
            text.textSize = l.px(36f)
            drawLine(canvas, f.callTitle, PixelRect(caller.left, top, caller.width, titleHeight), center = true)
            text.color = t.onSurfaceVariant
            text.textSize = l.px(20f)
            drawLine(canvas, f.callSubtitle, PixelRect(caller.left, top + titleHeight, caller.width, l.px(32f).toInt()), center = true)
        }
        for (hit in l.hits) {
            when (hit.target) {
                PhoneTarget.Answer -> button(canvas, f, hit.target, hit.rect, GREEN, Icon.CALL, Color.WHITE)
                PhoneTarget.Decline, PhoneTarget.HangUp -> button(canvas, f, hit.target, hit.rect, RED, Icon.CALL_END, Color.WHITE)
                PhoneTarget.Mute -> if (f.muted) {
                    button(canvas, f, hit.target, hit.rect, t.onSurface, Icon.MIC_OFF, t.surfaceTonal)
                } else {
                    button(canvas, f, hit.target, hit.rect, t.surfaceTonal, Icon.MIC, t.onSurface)
                }
                PhoneTarget.CallKeypad -> if (view.keypad) {
                    button(canvas, f, hit.target, hit.rect, t.onSurface, Icon.DIALPAD, t.surfaceTonal)
                } else {
                    button(canvas, f, hit.target, hit.rect, t.surfaceTonal, Icon.DIALPAD, t.onSurface)
                }
                else -> Unit
            }
        }
    }

    private fun button(canvas: Canvas, f: PhoneFrame, target: PhoneTarget, r: PixelRect, color: Int, icon: Icon, iconColor: Int) {
        fill.color = color
        canvas.drawCircle(r.left + r.width / 2f, r.top + r.height / 2f, min(r.width, r.height) / 2f, fill)
        if (f.pressed == target) {
            fill.color = PRESSED_ON_COLOUR
            canvas.drawCircle(r.left + r.width / 2f, r.top + r.height / 2f, min(r.width, r.height) / 2f, fill)
        }
        drawIcon(canvas, icon, r, min(r.width, r.height) * 0.45f, iconColor)
    }

    private fun pressedCircle(canvas: Canvas, f: PhoneFrame, target: PhoneTarget, r: PixelRect) {
        if (f.pressed != target) return
        fill.color = f.theme.pressed
        canvas.drawCircle(r.left + r.width / 2f, r.top + r.height / 2f, min(r.width, r.height) / 2f, fill)
    }

    private fun drawIcon(canvas: Canvas, icon: Icon, r: PixelRect, size: Float, color: Int) {
        canvas.save()
        canvas.translate(r.left + (r.width - size) / 2f, r.top + (r.height - size) / 2f)
        canvas.scale(size / ICON_UNITS, size / ICON_UNITS)
        fill.color = color
        canvas.drawPath(icon.path, fill)
        canvas.restore()
    }

    private fun drawLine(canvas: Canvas, value: String, area: PixelRect, center: Boolean) {
        if (area.width <= 0 || value.isEmpty()) return
        val shown = TextUtils.ellipsize(value, text, area.width.toFloat(), TextUtils.TruncateAt.END).toString()
        val m = text.fontMetrics
        val baseline = area.top + (area.height - (m.descent - m.ascent)) / 2f - m.ascent
        val x = if (center) area.left + (area.width - text.measureText(shown)) / 2f else area.left.toFloat()
        canvas.drawText(shown, x, baseline, text)
    }

    private fun inset(r: PixelRect, by: Int) = PixelRect(r.left + by, r.top + by, (r.width - 2 * by).coerceAtLeast(1), (r.height - 2 * by).coerceAtLeast(1))

    private fun rectOf(r: PixelRect) = RectF(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())

    /** Material Symbols' 24x24 paths (Apache 2.0). */
    private enum class Icon(data: String) {
        CALL(
            "M6.62 10.79c1.44 2.83 3.76 5.14 6.59 6.59l2.2-2.2c.27-.27.67-.36 1.02-.24 1.12.37 2.33.57 3.57.57.55 0 1 .45 1 1V20" +
                "c0 .55-.45 1-1 1-9.39 0-17-7.61-17-17 0-.55.45-1 1-1h3.5c.55 0 1 .45 1 1 0 1.25.2 2.45.57 3.57.11.35.03.74-.25 1.02l-2.2 2.2z",
        ),
        CALL_END(
            "M12 9c-1.6 0-3.15.25-4.6.72v3.1c0 .39-.23.74-.56.9-.98.49-1.87 1.12-2.66 1.85-.18.18-.43.28-.7.28-.28 0-.53-.11-.71-.29" +
                "L.29 13.08c-.18-.17-.29-.42-.29-.7 0-.28.11-.53.29-.71C3.34 8.78 7.46 7 12 7s8.66 1.78 11.71 4.67c.18.18.29.43.29.71 " +
                "0 .28-.11.53-.29.71l-2.48 2.48c-.18.18-.43.29-.71.29-.27 0-.52-.11-.7-.28-.79-.74-1.69-1.36-2.67-1.85-.33-.16-.56-.5" +
                "-.56-.9v-3.1C15.15 9.25 13.6 9 12 9z",
        ),
        MIC(
            "M12 14c1.66 0 2.99-1.34 2.99-3L15 5c0-1.66-1.34-3-3-3S9 3.34 9 5v6c0 1.66 1.34 3 3 3zm5.3-3c0 3-2.54 5.1-5.3 5.1" +
                "S6.7 14 6.7 11H5c0 3.41 2.72 6.23 6 6.72V21h2v-3.28c3.28-.48 6-3.3 6-6.72h-1.7z",
        ),
        MIC_OFF(
            "M19 11h-1.7c0 .74-.16 1.43-.43 2.05l1.23 1.23c.56-.98.9-2.09.9-3.28zm-4.02.17c0-.06.02-.11.02-.17V5c0-1.66-1.34-3" +
                "-3-3S9 3.34 9 5v.18l5.98 5.99zM4.27 3L3 4.27l6.01 6.01V11c0 1.66 1.33 3 2.99 3 .22 0 .44-.03.65-.08l1.66 1.66" +
                "c-.71.33-1.5.52-2.31.52-2.76 0-5.3-2.1-5.3-5.1H5c0 3.41 2.72 6.23 6 6.72V21h2v-3.28c.91-.13 1.77-.45 2.54-.9" +
                "L19.73 21 21 19.73 4.27 3z",
        ),
        DIALPAD(
            "M12 19c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zM6 1c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm0 6c-1.1 0-2 .9" +
                "-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm0 6c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm12-8c1.1 0 2-.9 2-2s-.9-2-2-2-2" +
                " .9-2 2 .9 2 2 2zm-6 8c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm6 0c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2z" +
                "m0-6c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm-6 0c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm0-6c-1.1 0-2 .9" +
                "-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2z",
        ),
        BACKSPACE(
            "M22 3H7c-.69 0-1.23.35-1.59.88L0 12l5.41 8.11c.36.53.9.89 1.59.89h15c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2zm0 16H7.07" +
                "L2.4 12l4.66-7H22v14zm-11.59-2L14 13.41 17.59 17 19 15.59 15.41 12 19 8.41 17.59 7 14 10.59 10.41 7 9 8.41 " +
                "12.59 12 9 15.59z",
        ),
        ;

        val path: Path = PathParser.createPathFromPathData(data)
    }

    private companion object {
        const val CORNER_DP = 24f
        const val ICON_UNITS = 24f
        val GREEN = 0xFF1E8E3E.toInt()
        val RED = 0xFFD93025.toInt()
        const val PRESSED_ON_COLOUR = 0x24000000
        val TAB_LABELS = mapOf(PhoneTab.RECENTS to "Recents", PhoneTab.CONTACTS to "Contacts", PhoneTab.KEYPAD to "Keypad")
    }
}
