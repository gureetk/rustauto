package ca.gureet.rustauto.template

import ca.gureet.rustauto.compositor.PixelRect
import kotlin.math.roundToInt

/** A key on rustauto's on-screen keyboard. */
sealed interface Key {
    /** Types [text]. */
    data class Text(val text: String) : Key

    data object Space : Key

    data object Backspace : Key

    /** Submits the search. */
    data object Search : Key

    /** Switches between letters and numbers. */
    data object Mode : Key
}

/** A [key] drawn at [rect]. */
data class KeyRect(val key: Key, val rect: PixelRect)

/**
 * The keyboard for search screens. Android Auto draws its own keyboard on the
 * car screen for a `SearchTemplate`, so rustauto does too: four rows of keys,
 * letters or numbers, with backspace, space and a search key.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
object Keyboard {
    /** Gap between keys, in dp. */
    const val GAP_DP = 6f

    /** Key height in dp; the keyboard is four of these plus gaps. */
    const val KEY_DP = 48f

    /** The keyboard never takes more than this share of the screen's height. */
    const val MAX_HEIGHT_FRACTION = 0.55f

    /** Keys wider than this are pointless; the keyboard is centred on wide screens. */
    const val MAX_KEY_WIDTH_DP = 72f

    private val LETTERS = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    private val NUMBERS = listOf("1234567890", "-/:;()&@\"", ".,?!'#+*")

    /** The keyboard's height for an area [areaHeight] pixels tall. */
    fun height(areaHeight: Int, density: Float, scale: Float): Int {
        val gap = (GAP_DP * density * scale).roundToInt()
        val wanted = (4 * KEY_DP * density * scale).roundToInt() + 5 * gap
        return wanted.coerceAtMost((areaHeight * MAX_HEIGHT_FRACTION).roundToInt()).coerceAtLeast(1)
    }

    /**
     * Lays the keys out in [area]: letters, or numbers and symbols when
     * [numbers] is set. Every row is as wide as the top row's ten keys; the
     * last letter row has backspace at its end, and the bottom row is the
     * mode switch, space and search.
     */
    fun keys(area: PixelRect, numbers: Boolean, density: Float, scale: Float): List<KeyRect> {
        val gap = (GAP_DP * density * scale).roundToInt().coerceAtLeast(1)
        val keyHeight = ((area.height - 5 * gap) / 4).coerceAtLeast(1)
        val maxKey = (MAX_KEY_WIDTH_DP * density * scale).roundToInt()
        val key = ((area.width - 11 * gap) / 10).coerceIn(1, maxKey.coerceAtLeast(1))
        val rowWidth = 10 * key + 9 * gap
        val left = area.left + (area.width - rowWidth) / 2
        val rows = if (numbers) NUMBERS else LETTERS
        val out = mutableListOf<KeyRect>()

        fun top(row: Int) = area.top + gap + row * (keyHeight + gap)

        // Rows 0 and 1: characters, centred.
        for (row in 0..1) {
            val chars = rows[row]
            val width = chars.length * key + (chars.length - 1) * gap
            var x = left + (rowWidth - width) / 2
            for (c in chars) {
                out += KeyRect(Key.Text(c.toString()), PixelRect(x, top(row), key, keyHeight))
                x += key + gap
            }
        }

        // Row 2: characters, then backspace filling the rest of the row.
        val third = rows[2]
        var x = left
        for (c in third) {
            out += KeyRect(Key.Text(c.toString()), PixelRect(x, top(2), key, keyHeight))
            x += key + gap
        }
        out += KeyRect(Key.Backspace, PixelRect(x, top(2), (left + rowWidth - x).coerceAtLeast(key), keyHeight))

        // Row 3: mode, space, search.
        val side = 2 * key + gap
        out += KeyRect(Key.Mode, PixelRect(left, top(3), side, keyHeight))
        val spaceLeft = left + side + gap
        val searchLeft = left + rowWidth - side
        out += KeyRect(Key.Space, PixelRect(spaceLeft, top(3), (searchLeft - gap - spaceLeft).coerceAtLeast(1), keyHeight))
        out += KeyRect(Key.Search, PixelRect(searchLeft, top(3), side, keyHeight))
        return out
    }

    /** [text] after pressing [key]. */
    fun type(text: String, key: Key): String = when (key) {
        is Key.Text -> (text + key.text).take(MAX_LENGTH)
        Key.Space -> if (text.isEmpty() || text.endsWith(' ')) text else (text + " ").take(MAX_LENGTH)
        Key.Backspace -> text.dropLast(1)
        Key.Search, Key.Mode -> text
    }

    /** Longest query the keyboard types. */
    const val MAX_LENGTH = 80
}
