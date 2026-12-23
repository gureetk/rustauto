package ca.gureet.rustauto.phone

import ca.gureet.rustauto.compositor.PixelRect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class PhoneTab { RECENTS, CONTACTS, KEYPAD }

/** Something on the phone screen a finger can tap. */
sealed interface PhoneTarget {
    data class Tab(val tab: PhoneTab) : PhoneTarget
    data class Row(val index: Int) : PhoneTarget
    data class Digit(val char: Char) : PhoneTarget
    data object Backspace : PhoneTarget
    data object Dial : PhoneTarget
    data object Answer : PhoneTarget
    data object Decline : PhoneTarget
    data object HangUp : PhoneTarget
    data object Mute : PhoneTarget
    data object CallKeypad : PhoneTarget
    data object DismissNotice : PhoneTarget
}

data class PhoneHit(val target: PhoneTarget, val rect: PixelRect)

/** What the phone screen shows: the tabs, the call, or a message about a call that isn't happening. */
sealed interface PhoneView {
    data class Browse(val tab: PhoneTab) : PhoneView
    data class InCall(val ringing: Boolean, val fullControl: Boolean, val keypad: Boolean) : PhoneView
    data object Notice : PhoneView
}

/**
 * Where everything on the phone screen goes, inside [area] (the same card
 * the media screen uses). Pure Kotlin, so it's unit tested.
 */
data class PhoneLayout(
    val area: PixelRect,
    val unit: Float,
    val view: PhoneView,
    val hits: List<PhoneHit>,
    /** The scrolling list's viewport (recents and contacts), rows clipped to it. */
    val list: PixelRect?,
    val rowHeight: Int,
    val scroll: Int,
    val maxScroll: Int,
    /** The typed number on the keypad tab. */
    val number: PixelRect?,
    /** The caller's name and the call's state, or the notice's text. */
    val caller: PixelRect?,
) {
    fun px(dp: Float): Float = dp * unit

    fun hit(x: Int, y: Int): PhoneTarget? = hits.firstOrNull { h ->
        inside(h.rect, x, y) && (h.target !is PhoneTarget.Row || list == null || inside(list, x, y))
    }?.target

    /** The list's rows at least partly on screen, by index. */
    val visibleRows: List<Int> get() = hits.mapNotNull { (it.target as? PhoneTarget.Row)?.index }

    fun rectOf(target: PhoneTarget): PixelRect? = hits.firstOrNull { it.target == target }?.rect

    companion object {
        const val PAD_DP = 16f
        const val TAB_DP = 56f
        const val ROW_DP = 72f
        const val NUMBER_DP = 64f
        const val CALL_BUTTON_DP = 72f
        const val BUTTON_GAP_DP = 32f
        const val NOTICE_BUTTON_DP = 200f
        const val KEY_GAP_DP = 8f
        const val MAX_KEY_DP = 88f
        const val KEYS = "123456789*0#"

        /**
         * [unit] is pixels per dp (density times the UI scale); [rows] is how
         * many rows the list tab has; [scroll] is clamped to what fits.
         */
        fun compute(area: PixelRect, unit: Float, view: PhoneView, rows: Int, scroll: Int): PhoneLayout {
            fun px(dp: Float) = (dp * unit).roundToInt()
            val pad = px(PAD_DP)
            val inner = PixelRect(area.left + pad, area.top + pad, max(1, area.width - 2 * pad), max(1, area.height - 2 * pad))
            val hits = mutableListOf<PhoneHit>()
            return when (view) {
                is PhoneView.Browse -> {
                    val tabHeight = px(TAB_DP)
                    PhoneTab.entries.forEachIndexed { i, tab ->
                        val left = inner.left + inner.width * i / PhoneTab.entries.size
                        val right = inner.left + inner.width * (i + 1) / PhoneTab.entries.size
                        hits += PhoneHit(PhoneTarget.Tab(tab), PixelRect(left, inner.top, right - left, tabHeight))
                    }
                    val bodyTop = inner.top + tabHeight + px(KEY_GAP_DP)
                    val body = PixelRect(inner.left, bodyTop, inner.width, max(1, inner.bottom - bodyTop))
                    if (view.tab == PhoneTab.KEYPAD) {
                        val number = keypad(body, unit, dial = true, hits)
                        PhoneLayout(area, unit, view, hits, null, 0, 0, 0, number, null)
                    } else {
                        val rowHeight = px(ROW_DP)
                        val maxScroll = max(0, rows * rowHeight - body.height)
                        val s = scroll.coerceIn(0, maxScroll)
                        val first = s / max(1, rowHeight)
                        val last = min(rows - 1, (s + body.height) / max(1, rowHeight))
                        for (i in first..last) {
                            hits += PhoneHit(PhoneTarget.Row(i), PixelRect(body.left, body.top + i * rowHeight - s, body.width, rowHeight))
                        }
                        PhoneLayout(area, unit, view, hits, body, rowHeight, s, maxScroll, null, null)
                    }
                }
                is PhoneView.InCall -> {
                    val size = px(CALL_BUTTON_DP)
                    val gap = px(BUTTON_GAP_DP)
                    val buttons = when {
                        view.ringing -> listOf(PhoneTarget.Decline, PhoneTarget.Answer)
                        view.fullControl -> listOf(PhoneTarget.Mute, PhoneTarget.CallKeypad, PhoneTarget.HangUp)
                        else -> listOf(PhoneTarget.HangUp)
                    }
                    val total = buttons.size * size + (buttons.size - 1) * gap
                    val top = inner.bottom - size
                    buttons.forEachIndexed { i, target ->
                        hits += PhoneHit(target, PixelRect(inner.left + (inner.width - total) / 2 + i * (size + gap), top, size, size))
                    }
                    val above = PixelRect(inner.left, inner.top, inner.width, max(1, top - px(KEY_GAP_DP) * 2 - inner.top))
                    val caller = if (view.keypad && !view.ringing) {
                        val strip = PixelRect(above.left, above.top, above.width, min(above.height, px(TAB_DP)))
                        val keysTop = strip.bottom + px(KEY_GAP_DP)
                        keypad(PixelRect(above.left, keysTop, above.width, max(1, above.bottom - keysTop)), unit, dial = false, hits)
                        strip
                    } else {
                        above
                    }
                    PhoneLayout(area, unit, view, hits, null, 0, 0, 0, null, caller)
                }
                PhoneView.Notice -> {
                    val width = min(inner.width, px(NOTICE_BUTTON_DP))
                    val top = inner.bottom - px(CALL_BUTTON_DP)
                    hits += PhoneHit(PhoneTarget.DismissNotice, PixelRect(inner.left + (inner.width - width) / 2, top, width, px(CALL_BUTTON_DP)))
                    val message = PixelRect(inner.left, inner.top, inner.width, max(1, top - px(KEY_GAP_DP) * 2 - inner.top))
                    PhoneLayout(area, unit, view, hits, null, 0, 0, 0, null, message)
                }
            }
        }

        /**
         * The twelve keys in [body], with the typed number (returned) and,
         * with [dial], a call button and backspace: beside the keys on a wide
         * area, above and below them on a tall one.
         */
        private fun keypad(body: PixelRect, unit: Float, dial: Boolean, hits: MutableList<PhoneHit>): PixelRect {
            fun px(dp: Float) = (dp * unit).roundToInt()
            val gap = px(KEY_GAP_DP)
            val numberHeight = px(NUMBER_DP)
            val callSize = px(CALL_BUTTON_DP)
            val wide = dial && body.width > body.height * 13 / 10
            val keysArea: PixelRect
            val number: PixelRect
            if (!dial) {
                keysArea = body
                number = PixelRect(body.left, body.top, body.width, 0)
            } else if (wide) {
                val side = body.width * 45 / 100
                number = PixelRect(body.left, body.top + (body.height - numberHeight - gap - callSize) / 2, side, numberHeight)
                hits += PhoneHit(PhoneTarget.Dial, PixelRect(body.left + (side - callSize) / 2, number.bottom + gap, callSize, callSize))
                keysArea = PixelRect(body.left + side + gap, body.top, max(1, body.width - side - gap), body.height)
            } else {
                number = PixelRect(body.left, body.top, body.width, numberHeight)
                hits += PhoneHit(PhoneTarget.Dial, PixelRect(body.left + (body.width - callSize) / 2, body.bottom - callSize, callSize, callSize))
                val top = number.bottom + gap
                keysArea = PixelRect(body.left, top, body.width, max(1, body.bottom - callSize - gap - top))
            }
            if (dial) {
                hits += PhoneHit(PhoneTarget.Backspace, PixelRect(number.right - numberHeight, number.top, numberHeight, numberHeight))
            }
            val key = max(1, min(min((keysArea.width - 2 * gap) / 3, (keysArea.height - 3 * gap) / 4), px(MAX_KEY_DP)))
            val gridWidth = 3 * key + 2 * gap
            val gridHeight = 4 * key + 3 * gap
            val left = keysArea.left + (keysArea.width - gridWidth) / 2
            val top = keysArea.top + (keysArea.height - gridHeight) / 2
            KEYS.forEachIndexed { i, c ->
                hits += PhoneHit(PhoneTarget.Digit(c), PixelRect(left + (i % 3) * (key + gap), top + (i / 3) * (key + gap), key, key))
            }
            return number
        }

        private fun inside(r: PixelRect, x: Int, y: Int) = x >= r.left && x < r.right && y >= r.top && y < r.bottom
    }
}
