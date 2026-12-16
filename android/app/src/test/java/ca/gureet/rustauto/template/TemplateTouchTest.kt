package ca.gureet.rustauto.template

import ca.gureet.rustauto.compositor.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TemplateTouchTest {
    private val measure = TextMeasure { text, size -> text.length * size * 0.55f }
    private val area = PixelRect(76, 0, 724, 480)

    private fun screen(rows: Int) = CarScreen(
        template = "PlaceListNavigationTemplate",
        id = "list",
        kind = ScreenKind.MAP_WITH_CARD,
        header = ScreenHeader("Vela Maps"),
        list = ScreenList((0 until rows).map { ScreenRow(index = it, title = "Row $it", handle = it) }),
    )

    private fun layout(rows: Int, scroll: Int = 0) =
        TemplateLayout.compute(screen(rows), area, 1f, 1f, emptyList(), TemplateState(scroll = scroll), measure)

    @Test
    fun pressAndReleaseOnARowIsATap() {
        val l = layout(3)
        val row = l.rows[1]
        val touch = TemplateTouch()
        assertTrue(touch.press(row.rect.left + 10, row.rect.top + 10, l))
        assertEquals(TemplateTarget.Row(row.row), touch.pressed)
        assertEquals(0, touch.drag(row.rect.left + 12, row.rect.top + 12, l))
        assertEquals(TemplateTarget.Row(row.row), touch.release(row.rect.left + 12, row.rect.top + 12, l))
        assertNull(touch.pressed)
    }

    @Test
    fun slidingOffARowCancelsTheTap() {
        val l = layout(3)
        val touch = TemplateTouch()
        val row = l.rows[0]
        touch.press(row.rect.left + 10, row.rect.top + 10, l)
        // The list doesn't scroll, so a drag just moves the finger off.
        touch.drag(row.rect.left + 10, l.rows[2].rect.top + 10, l)
        assertNull(touch.pressed)
        assertNull(touch.release(row.rect.left + 10, l.rows[2].rect.top + 10, l))
    }

    @Test
    fun draggingALongListScrollsIt() {
        val l = layout(12)
        assertTrue(l.maxScroll > 0)
        val touch = TemplateTouch()
        val row = l.rows[3]
        val x = row.rect.left + 10
        val y = row.rect.top + 10
        touch.press(x, y, l)
        // Within the slop: nothing.
        assertEquals(0, touch.drag(x, y - 4, l))
        assertFalse(touch.scrolling)
        // Past it: scrolls by the finger's travel since the last event, and the press is gone.
        assertEquals(26, touch.drag(x, y - 30, l))
        assertTrue(touch.scrolling)
        assertNull(touch.pressed)
        assertEquals(20, touch.drag(x, y - 50, l))
        assertNull(touch.release(x, y - 50, l))
    }

    @Test
    fun pressOnTheMapIsNotForTheTemplate() {
        val l = layout(3)
        assertFalse(TemplateTouch().press(area.right - 100, 240, l))
    }
}
