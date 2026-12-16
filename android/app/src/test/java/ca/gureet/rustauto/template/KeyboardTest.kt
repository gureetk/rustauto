package ca.gureet.rustauto.template

import ca.gureet.rustauto.compositor.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardTest {
    private val area = PixelRect(76, 216, 724, 264)

    @Test
    fun lettersFillFourRowsInsideTheArea() {
        val keys = Keyboard.keys(area, numbers = false, density = 1f, scale = 1f)
        // 10 + 9 + 7 letters, backspace, then mode, space and search.
        assertEquals(30, keys.size)
        assertTrue(keys.all { it.rect.left >= area.left && it.rect.right <= area.right })
        assertTrue(keys.all { it.rect.top >= area.top && it.rect.bottom <= area.bottom })
        assertEquals(4, keys.map { it.rect.top }.toSet().size)
        // Keys don't overlap.
        for (a in keys) for (b in keys) {
            if (a === b) continue
            val overlap = a.rect.left < b.rect.right && b.rect.left < a.rect.right &&
                a.rect.top < b.rect.bottom && b.rect.top < a.rect.bottom
            assertTrue("${a.key} overlaps ${b.key}", !overlap)
        }
        val backspace = keys.single { it.key == Key.Backspace }
        val p = keys.single { it.key == Key.Text("p") }
        assertEquals(p.rect.right, backspace.rect.right)
        val space = keys.single { it.key == Key.Space }
        assertTrue(space.rect.width > p.rect.width * 3)
    }

    @Test
    fun keysStopGrowingOnWideScreens() {
        val wide = PixelRect(0, 300, 1800, 300)
        val keys = Keyboard.keys(wide, numbers = false, density = 1f, scale = 1f)
        val q = keys.single { it.key == Key.Text("q") }
        assertEquals(Keyboard.MAX_KEY_WIDTH_DP.toInt(), q.rect.width)
        // Centred.
        val p = keys.single { it.key == Key.Text("p") }
        assertEquals(wide.left + wide.width / 2, (q.rect.left + p.rect.right) / 2, 2)
    }

    @Test
    fun numbersPageHasDigits() {
        val keys = Keyboard.keys(area, numbers = true, density = 1f, scale = 1f)
        assertTrue(keys.any { it.key == Key.Text("7") })
        assertTrue(keys.none { it.key == Key.Text("q") })
    }

    @Test
    fun heightIsCappedForShortScreens() {
        assertEquals(4 * 48 + 5 * 6, Keyboard.height(800, density = 1f, scale = 1f))
        assertEquals((300 * Keyboard.MAX_HEIGHT_FRACTION).toInt(), Keyboard.height(300, density = 1f, scale = 1f))
    }

    @Test
    fun typing() {
        var text = ""
        for (key in listOf(Key.Text("g"), Key.Text("a"), Key.Text("s"), Key.Space, Key.Space, Key.Text("x"), Key.Backspace)) {
            text = Keyboard.type(text, key)
        }
        assertEquals("gas ", text)
        assertEquals("", Keyboard.type("", Key.Space))
        assertEquals("", Keyboard.type("", Key.Backspace))
        assertEquals("gas", Keyboard.type("gas", Key.Search))
        assertEquals(Keyboard.MAX_LENGTH, Keyboard.type("a".repeat(Keyboard.MAX_LENGTH), Key.Text("b")).length)
    }

    private fun assertEquals(expected: Int, actual: Int, delta: Int) =
        org.junit.Assert.assertEquals(expected.toFloat(), actual.toFloat(), delta.toFloat())
}
