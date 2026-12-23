package ca.gureet.rustauto.phone

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.CardMotion
import ca.gureet.rustauto.theme.Motion
import ca.gureet.rustauto.theme.WidgetCards
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.min

/**
 * One row of the recents or contacts list, already worded. [avatar] is the
 * name its round initial comes from, or null for a number with no name (a
 * person glyph instead).
 */
data class PhoneRow(val title: String, val subtitle: String, val missed: Boolean = false, val avatar: String? = null)

/** Everything the painter needs for one frame. */
data class PhoneFrame(
    val layout: PhoneLayout,
    val theme: CarTheme,
    val pressed: PhoneTarget?,
    /** The rows on screen ([PhoneLayout.visibleRows]), by index. */
    val rows: Map<Int, PhoneRow> = emptyMap(),
    /** Shown in the list's place when it has no rows (no permission, or nothing there). */
    val empty: String? = null,
    val typed: String = "",
    val callTitle: String = "",
    val callSubtitle: String = "",
    /** The caller's name for their round initial, or null for a person glyph. */
    val callAvatar: String? = null,
    val muted: Boolean = false,
    /** The message shown for [PhoneView.Notice]. */
    val notice: DialNotice? = null,
)

/**
 * Paints the phone screen ([PhoneLayout]) into its layer.
 *
 * Opening, the card rises into place, or grows out of the launcher's phone
 * tile ([openFrom]); closing, it sinks and fades ([CardMotion], on the GPU).
 * The selected tab's pill slides to a newly picked tab, and while a call
 * rings, soft rings pulse out of the Answer button: only the square around
 * it is repainted for them ([dirty]).
 *
 * GL thread, except [show] and [openFrom].
 */
class PhonePainter : CanvasLayer.Painter {
    private val frame = AtomicReference<PhoneFrame?>(null)
    private val painted = AtomicReference<PhoneFrame?>(null)
    private val cards = WidgetCards()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val medium = Typeface.create(Typeface.DEFAULT, 500, false)
    private val rect = RectF()

    private val cardMotion = CardMotion(CardMotion.Style.SLIDE)
    private var lastLayout: PhoneLayout? = null

    /** The frame [dirty] clipped the next paint for; that paint draws it, not a newer one. */
    private var dirtyFor: PhoneFrame? = null

    /** The selected tab's pill: the tab it's on, and where it's sliding from and to since [tabStart]. */
    private var pillTab: PhoneTab? = null
    private val pillFrom = RectF()
    private val pillTo = RectF()
    private var tabStart = 0L

    fun show(next: PhoneFrame?) {
        frame.set(next)
    }

    /** The next time the screen opens, it grows out of [tile] (the launcher's phone tile). Main thread, before [show]. */
    fun openFrom(tile: PixelRect?) {
        cardMotion.openFrom(tile)
    }

    private fun sync(nowMs: Long) {
        val wanted = frame.get() != null
        // Opening again starts with the pill in place.
        if (!wanted) pillTab = null
        cardMotion.sync(wanted, nowMs)
    }

    override fun needsPaint(): Boolean {
        val now = SystemClock.uptimeMillis()
        sync(now)
        // Going out: the pixels stay as they are while the layer slides and fades.
        val next = frame.get() ?: return false
        return painted.get() != next || pillMoving(now) || pulsing(next)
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

    /** While only the ringing pulse moves, just the square around the Answer button is painted again. */
    override fun dirty(): Rect? {
        dirtyFor = null
        val next = frame.get() ?: return null
        if (painted.get() != next || !pulsing(next)) return null
        val now = SystemClock.uptimeMillis()
        if (cardMotion.running(now) || pillMoving(now)) return null
        val answer = next.layout.rectOf(PhoneTarget.Answer) ?: return null
        val reach = ceil(min(answer.width, answer.height) / 2f * PULSE_GROWTH).toInt() + 2
        dirtyFor = next
        return Rect(answer.left - reach, answer.top - reach, answer.right + reach, answer.bottom + reach)
    }

    override fun paint(canvas: Canvas) {
        // A frame that changed since dirty() waits for the next paint, which draws it whole.
        val current = dirtyFor ?: frame.get()
        dirtyFor = null
        val now = SystemClock.uptimeMillis()
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (current != null) {
            lastLayout = current.layout
            trackPill(current, now)
            try {
                paintFrame(canvas, current, now)
            } catch (e: RuntimeException) {
                Log.w("rustauto", "phone screen paint failed", e)
            }
        }
        painted.set(current)
    }

    private fun pulsing(f: PhoneFrame): Boolean = !Motion.reduced && (f.layout.view as? PhoneView.InCall)?.ringing == true

    private fun pillMoving(nowMs: Long): Boolean = pillTab != null && !Motion.reduced && nowMs - tabStart < TAB_MS

    /** Starts the pill sliding when the selected tab changes; keeps it on its tab when the card moves or resizes. */
    private fun trackPill(f: PhoneFrame, nowMs: Long) {
        val view = f.layout.view as? PhoneView.Browse
        if (view == null) {
            pillTab = null
            return
        }
        val target = tabRect(f.layout, view.tab) ?: return
        when {
            pillTab == null -> {
                pillFrom.set(target)
                pillTo.set(target)
                tabStart = 0L
            }
            view.tab != pillTab -> {
                pillAt(nowMs, rect)
                pillFrom.set(rect)
                pillTo.set(target)
                tabStart = nowMs
            }
            else -> pillTo.set(target)
        }
        pillTab = view.tab
    }

    /** Where the selected tab's pill is at [nowMs], into [out]. */
    private fun pillAt(nowMs: Long, out: RectF) {
        val t = if (Motion.reduced) 1f else ((nowMs - tabStart).toFloat() / TAB_MS).coerceIn(0f, 1f)
        val e = Motion.EMPHASIZED_DECELERATE.at(t)
        out.set(
            pillFrom.left + (pillTo.left - pillFrom.left) * e,
            pillFrom.top + (pillTo.top - pillFrom.top) * e,
            pillFrom.right + (pillTo.right - pillFrom.right) * e,
            pillFrom.bottom + (pillTo.bottom - pillFrom.bottom) * e,
        )
    }

    private fun tabRect(l: PhoneLayout, tab: PhoneTab): RectF? {
        val r = l.rectOf(PhoneTarget.Tab(tab)) ?: return null
        return rectOf(inset(r, l.px(4f).toInt()))
    }

    private fun paintFrame(canvas: Canvas, f: PhoneFrame, now: Long) {
        val l = f.layout
        val t = f.theme
        cards.draw(canvas, rectOf(l.area), l.px(CORNER_DP), t, l.px(1f))
        text.typeface = medium
        when (val view = l.view) {
            is PhoneView.Browse -> {
                if (pillTab != null) {
                    pillAt(now, rect)
                    fill.color = t.surfaceTonal
                    canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, fill)
                }
                for (hit in l.hits) {
                    val tab = (hit.target as? PhoneTarget.Tab)?.tab ?: continue
                    val selected = tab == view.tab
                    if (!selected && f.pressed == hit.target) {
                        fill.color = t.pressed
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
            is PhoneView.InCall -> drawCall(canvas, f, view, now)
            PhoneView.Notice -> drawNotice(canvas, f)
        }
    }

    /** The notice's title and detail, wrapped and centred, over its OK button. */
    private fun drawNotice(canvas: Canvas, f: PhoneFrame) {
        val l = f.layout
        val t = f.theme
        val notice = f.notice ?: return
        val area = l.caller ?: return
        val gap = l.px(12f)
        // Every word matters here, so on a small card the text shrinks until it all fits.
        var scale = 1f
        var title = wrapped(notice.title, l.px(NOTICE_TITLE_DP), t.onSurface, area.width)
        var detail = wrapped(notice.detail, l.px(NOTICE_DETAIL_DP), t.onSurfaceVariant, area.width)
        while (title.height + gap + detail.height > area.height && scale > MIN_NOTICE_SCALE) {
            scale -= 0.1f
            title = wrapped(notice.title, l.px(NOTICE_TITLE_DP) * scale, t.onSurface, area.width)
            detail = wrapped(notice.detail, l.px(NOTICE_DETAIL_DP) * scale, t.onSurfaceVariant, area.width)
        }
        canvas.save()
        canvas.translate(area.left.toFloat(), area.top + (area.height - title.height - gap - detail.height) / 2f)
        title.draw(canvas)
        canvas.translate(0f, title.height + gap)
        detail.draw(canvas)
        canvas.restore()

        val ok = l.rectOf(PhoneTarget.DismissNotice) ?: return
        rect.set(rectOf(ok))
        fill.color = t.surfaceTonal
        canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, fill)
        if (f.pressed == PhoneTarget.DismissNotice) {
            fill.color = t.pressed
            canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, fill)
        }
        text.color = t.onSurface
        text.textSize = l.px(24f)
        drawLine(canvas, "OK", ok, center = true)
    }

    private fun wrapped(value: String, size: Float, color: Int, width: Int): StaticLayout {
        val paint = TextPaint(text)
        paint.textSize = size
        paint.color = color
        return StaticLayout.Builder.obtain(value, 0, value.length, paint, width.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()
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
        val avatar = l.px(AVATAR_DP)
        val textLeft = pad + avatar + pad
        for (hit in l.hits) {
            val index = (hit.target as? PhoneTarget.Row)?.index ?: continue
            val row = f.rows[index] ?: continue
            val r = hit.rect
            if (f.pressed == hit.target) {
                fill.color = t.pressed
                canvas.drawRect(rectOf(r), fill)
            }
            drawAvatar(canvas, row.avatar, r.left + pad + avatar / 2f, r.top + r.height / 2f, avatar / 2f, t)
            val textWidth = (r.width - textLeft - pad).toInt()
            text.color = if (row.missed) t.error else t.onSurface
            text.textSize = l.px(20f)
            val half = r.height / 2
            drawLine(canvas, row.title, PixelRect((r.left + textLeft).toInt(), r.top + half / 4, textWidth, half), center = false)
            text.color = t.onSurfaceVariant
            text.textSize = l.px(15f)
            drawLine(canvas, row.subtitle, PixelRect((r.left + textLeft).toInt(), r.top + half, textWidth, half * 3 / 4), center = false)
            fill.color = t.outline
            canvas.drawRect(r.left + textLeft, r.bottom - l.px(1f), r.right - pad, r.bottom.toFloat(), fill)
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
                drawIcon(canvas, PhoneIcon.BACKSPACE, backspace, l.px(28f), t.onSurfaceVariant)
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
        l.rectOf(PhoneTarget.Dial)?.let { button(canvas, f, PhoneTarget.Dial, it, PhoneIcon.GREEN, PhoneIcon.CALL, Color.WHITE) }
    }

    private fun drawCall(canvas: Canvas, f: PhoneFrame, view: PhoneView.InCall, now: Long) {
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
            val subtitleHeight = l.px(32f).toInt()
            val avatar = l.px(CALL_AVATAR_DP).toInt()
            val gap = l.px(16f).toInt()
            // The caller's round initial above their name, when there's room for it.
            val withAvatar = caller.height >= avatar + gap + titleHeight + subtitleHeight
            val block = titleHeight + subtitleHeight + if (withAvatar) avatar + gap else 0
            var top = caller.top + (caller.height - block) / 2
            if (withAvatar) {
                drawAvatar(canvas, f.callAvatar, caller.left + caller.width / 2f, top + avatar / 2f, avatar / 2f, t)
                top += avatar + gap
            }
            text.color = t.onSurface
            text.textSize = l.px(36f)
            drawLine(canvas, f.callTitle, PixelRect(caller.left, top, caller.width, titleHeight), center = true)
            text.color = t.onSurfaceVariant
            text.textSize = l.px(20f)
            drawLine(canvas, f.callSubtitle, PixelRect(caller.left, top + titleHeight, caller.width, subtitleHeight), center = true)
        }
        for (hit in l.hits) {
            when (hit.target) {
                PhoneTarget.Answer -> {
                    if (view.ringing && !Motion.reduced) drawPulse(canvas, hit.rect, now)
                    button(canvas, f, hit.target, hit.rect, PhoneIcon.GREEN, PhoneIcon.CALL, Color.WHITE)
                }
                PhoneTarget.Decline, PhoneTarget.HangUp ->
                    button(canvas, f, hit.target, hit.rect, PhoneIcon.RED, PhoneIcon.CALL_END, Color.WHITE)
                PhoneTarget.Mute -> if (f.muted) {
                    button(canvas, f, hit.target, hit.rect, t.onSurface, PhoneIcon.MIC_OFF, t.surfaceTonal)
                } else {
                    button(canvas, f, hit.target, hit.rect, t.surfaceTonal, PhoneIcon.MIC, t.onSurface)
                }
                PhoneTarget.CallKeypad -> if (view.keypad) {
                    button(canvas, f, hit.target, hit.rect, t.onSurface, PhoneIcon.DIALPAD, t.surfaceTonal)
                } else {
                    button(canvas, f, hit.target, hit.rect, t.surfaceTonal, PhoneIcon.DIALPAD, t.onSurface)
                }
                else -> Unit
            }
        }
    }

    /** Two soft green rings swelling out of the Answer button and fading, half a beat apart. */
    private fun drawPulse(canvas: Canvas, r: PixelRect, now: Long) {
        val cx = r.left + r.width / 2f
        val cy = r.top + r.height / 2f
        val radius = min(r.width, r.height) / 2f
        for (k in 0 until 2) {
            val phase = ((now + k * PULSE_MS / 2) % PULSE_MS).toFloat() / PULSE_MS
            val grown = Motion.STANDARD.at(phase)
            fill.color = withAlpha(PhoneIcon.GREEN, PULSE_ALPHA * (1f - phase))
            canvas.drawCircle(cx, cy, radius * (1f + PULSE_GROWTH * grown), fill)
        }
    }

    /** A round initial in a colour of its own for [name], or a person glyph for a number with no name. */
    private fun drawAvatar(canvas: Canvas, name: String?, cx: Float, cy: Float, radius: Float, t: CarTheme) {
        val initial = name?.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()
        if (name == null || initial == null) {
            fill.color = t.surfaceTonal
            canvas.drawCircle(cx, cy, radius, fill)
            fill.color = t.onSurfaceVariant
            PhoneIcon.PERSON.draw(canvas, cx, cy, radius * 1.15f, fill)
            return
        }
        fill.color = AVATAR_COLOURS[Math.floorMod(name.hashCode(), AVATAR_COLOURS.size)]
        canvas.drawCircle(cx, cy, radius, fill)
        val size = text.textSize
        val colour = text.color
        text.textSize = radius
        text.color = Color.WHITE
        val glyph = initial.toString()
        canvas.drawText(glyph, cx - text.measureText(glyph) / 2f, cy - (text.ascent() + text.descent()) / 2f, text)
        text.textSize = size
        text.color = colour
    }

    private fun button(canvas: Canvas, f: PhoneFrame, target: PhoneTarget, r: PixelRect, color: Int, icon: PhoneIcon, iconColor: Int) {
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

    private fun drawIcon(canvas: Canvas, icon: PhoneIcon, r: PixelRect, size: Float, color: Int) {
        fill.color = color
        icon.draw(canvas, r.left + r.width / 2f, r.top + r.height / 2f, size, fill)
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

    private fun withAlpha(color: Int, alpha: Float): Int = ((alpha.coerceIn(0f, 1f) * 255).toInt() shl 24) or (color and 0x00FFFFFF)

    private companion object {
        const val CORNER_DP = 24f
        const val PRESSED_ON_COLOUR = 0x24000000
        val TAB_LABELS = mapOf(PhoneTab.RECENTS to "Recents", PhoneTab.CONTACTS to "Contacts", PhoneTab.KEYPAD to "Keypad")

        /** The selected tab's pill sliding to another tab. */
        const val TAB_MS = 250L

        /** A list row's round initial, and the caller's on the call screen. */
        const val AVATAR_DP = 40f
        const val CALL_AVATAR_DP = 88f

        /** A notice's title and detail, and how far they may shrink to fit. */
        const val NOTICE_TITLE_DP = 36f
        const val NOTICE_DETAIL_DP = 24f
        const val MIN_NOTICE_SCALE = 0.5f

        /** One beat of the ringing pulse, how far a ring swells past the button (of its radius), and how strong it starts. */
        const val PULSE_MS = 1600L
        const val PULSE_GROWTH = 0.6f
        const val PULSE_ALPHA = 0.35f

        /** Muted, mid-tone colours that white initials read well on, day and night. */
        val AVATAR_COLOURS = intArrayOf(
            0xFF5C6BC0.toInt(),
            0xFF26A69A.toInt(),
            0xFFEF6C00.toInt(),
            0xFF8D6E63.toInt(),
            0xFFAB47BC.toInt(),
            0xFF1E88E5.toInt(),
            0xFF43A047.toInt(),
            0xFFD81B60.toInt(),
        )
    }
}
