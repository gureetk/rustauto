package ca.gureet.rustauto.launcher

import ca.gureet.rustauto.compositor.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherLayoutTest {
    /** Everything beside the rail on the DHU's 800x480 screen. */
    private val dhu = PixelRect(96, 12, 692, 456)

    private fun inside(outer: PixelRect, inner: PixelRect) =
        inner.left >= outer.left && inner.top >= outer.top && inner.right <= outer.right && inner.bottom <= outer.bottom

    private fun overlaps(a: PixelRect, b: PixelRect) =
        a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top

    @Test
    fun fewAppsGetFullSizeTiles() {
        val l = LauncherLayout.compute(dhu, density = 1f, uiScale = 1f, count = 4)
        assertEquals(4, l.tiles.size)
        l.tiles.forEach { assertEquals(128, it.rect.width) }
        // One row, under the title.
        assertTrue(l.tiles.all { it.rect.top == l.tiles[0].rect.top })
        assertTrue(l.tiles[0].rect.top >= l.title.bottom)
    }

    @Test
    fun manyAppsShrinkTilesToFitThemAll() {
        val l = LauncherLayout.compute(dhu, density = 1f, uiScale = 1f, count = 20)
        assertEquals(20, l.tiles.size)
        assertTrue(l.tiles[0].rect.width < 128)
        assertTrue(l.tiles[0].rect.width >= 88)
        for (t in l.tiles) {
            assertTrue(inside(dhu, t.rect))
            assertTrue(inside(t.rect, t.icon))
            assertTrue(inside(t.rect, t.label))
            assertFalse(overlaps(t.icon, t.label))
        }
        for (a in l.tiles) for (b in l.tiles) if (a !== b) assertFalse(overlaps(a.rect, b.rect))
    }

    @Test
    fun tooManyAppsLeavesTheRestOut() {
        val l = LauncherLayout.compute(dhu, density = 1f, uiScale = 1f, count = 100)
        assertTrue(l.tiles.size < 100)
        l.tiles.forEach { assertTrue(inside(dhu, it.rect)) }
    }

    @Test
    fun hitTestFindsTheTileUnderTheFinger() {
        val l = LauncherLayout.compute(dhu, density = 1f, uiScale = 1f, count = 3)
        val second = l.tiles[1].rect
        assertEquals(1, l.hitTest(second.left + 2, second.top + 2))
        assertNull(l.hitTest(dhu.left + 1, dhu.top + 1))
    }
}
