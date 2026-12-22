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
    fun tooManyAppsScrollInsteadOfDroppingAny() {
        val top = LauncherLayout.compute(dhu, density = 1f, uiScale = 1f, count = 40)
        assertTrue(top.maxScroll > 0)
        assertEquals(0, top.scroll)
        // Smallest tiles, and only the rows on screen.
        assertEquals(88, top.tiles[0].rect.width)
        assertEquals(0, top.tiles.first().index)
        assertTrue(top.tiles.size < 40)
        top.tiles.forEach { assertTrue(overlaps(top.grid, it.rect)) }

        // Scrolled to the end, the last entry (the car screen tile) is fully in view.
        val end = LauncherLayout.compute(dhu, density = 1f, uiScale = 1f, count = 40, scroll = 99_999)
        assertEquals(end.maxScroll, end.scroll)
        val last = end.tile(39)!!
        assertTrue(inside(end.grid, last.rect))
        assertEquals(end.contentHeight - end.grid.height, end.maxScroll)

        // Scrolling up clamps at the top.
        assertEquals(0, LauncherLayout.compute(dhu, density = 1f, uiScale = 1f, count = 40, scroll = -50).scroll)
    }

    @Test
    fun aGridThatFitsDoesNotScroll() {
        val l = LauncherLayout.compute(dhu, density = 1f, uiScale = 1f, count = 6, scroll = 200)
        assertEquals(0, l.maxScroll)
        assertEquals(0, l.scroll)
        assertEquals(6, l.tiles.size)
        l.tiles.forEach { assertTrue(inside(l.grid, it.rect)) }
    }

    @Test
    fun tilesCutOffByTheGridEdgeOnlyTapWhereTheyShow() {
        val l = LauncherLayout.compute(dhu, density = 1f, uiScale = 1f, count = 40, scroll = 40)
        // The first row is half scrolled up under the title: its visible part taps, the part under the title doesn't.
        val first = l.tile(0)!!
        assertTrue(first.rect.top < l.grid.top)
        assertEquals(0, l.hitTest(first.rect.left + 4, l.grid.top + 2))
        assertNull(l.hitTest(first.rect.left + 4, l.grid.top - 2))
        // Rows scrolled wholly out of view are left out.
        val far = LauncherLayout.compute(dhu, density = 1f, uiScale = 1f, count = 40, scroll = 400)
        assertNull(far.tile(0))
    }

    @Test
    fun hitTestFindsTheTileUnderTheFinger() {
        val l = LauncherLayout.compute(dhu, density = 1f, uiScale = 1f, count = 3)
        val second = l.tiles[1].rect
        assertEquals(1, l.hitTest(second.left + 2, second.top + 2))
        assertNull(l.hitTest(dhu.left + 1, dhu.top + 1))
    }
}
