package ca.gureet.rustauto.phone

import ca.gureet.rustauto.compositor.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneLayoutTest {
    /** The media screen's card on the DHU's 800x480 at 160 dpi, beside the rail. */
    private val dhu = PixelRect(88, 12, 700, 456)

    private fun contained(outer: PixelRect, inner: PixelRect) =
        inner.left >= outer.left && inner.top >= outer.top && inner.right <= outer.right && inner.bottom <= outer.bottom

    @Test
    fun onlyRowsOnScreenAreVisible() {
        val rowHeight = PhoneLayout.ROW_DP.toInt()
        val l = PhoneLayout.compute(dhu, 1f, PhoneView.Browse(PhoneTab.CONTACTS), rows = 2000, scroll = 100 * rowHeight + 10)
        assertEquals(100, l.visibleRows.first())
        assertTrue(l.visibleRows.size <= l.list!!.height / rowHeight + 2)
        assertEquals(emptyList<Int>(), PhoneLayout.compute(dhu, 1f, PhoneView.Browse(PhoneTab.CONTACTS), rows = 0, scroll = 0).visibleRows)
    }

    @Test
    fun tabsSplitTheTopAndListRowsScroll() {
        val l = PhoneLayout.compute(dhu, 1f, PhoneView.Browse(PhoneTab.RECENTS), rows = 20, scroll = 100)
        val tabs = l.hits.filter { it.target is PhoneTarget.Tab }
        assertEquals(3, tabs.size)
        assertEquals(PhoneTarget.Tab(PhoneTab.CONTACTS), l.hit(tabs[1].rect.left + 5, tabs[1].rect.top + 5))
        val list = l.list!!
        assertEquals(20 * 72 - list.height, l.maxScroll)
        assertEquals(100, l.scroll)
        // Row 1 starts at 72 - 100 above the list's top, so the first visible row is row 1.
        assertEquals(PhoneTarget.Row(1), l.hit(list.left + 5, list.top + 1))
        // Past the end of the list nothing is hit, and scrolling clamps.
        val end = PhoneLayout.compute(dhu, 1f, PhoneView.Browse(PhoneTab.RECENTS), rows = 20, scroll = 99_999)
        assertEquals(end.maxScroll, end.scroll)
        val short = PhoneLayout.compute(dhu, 1f, PhoneView.Browse(PhoneTab.CONTACTS), rows = 2, scroll = 50)
        assertEquals(0, short.scroll)
        assertNull(short.hit(list.left + 5, list.bottom - 2))
    }

    @Test
    fun keypadFitsBesideTheNumberOnAWideCard() {
        val l = PhoneLayout.compute(dhu, 1f, PhoneView.Browse(PhoneTab.KEYPAD), rows = 0, scroll = 0)
        val keys = l.hits.filter { it.target is PhoneTarget.Digit }
        assertEquals("123456789*0#", keys.joinToString("") { (it.target as PhoneTarget.Digit).char.toString() })
        val dial = l.rectOf(PhoneTarget.Dial)!!
        val number = l.number!!
        assertTrue(keys.all { contained(dhu, it.rect) && it.rect.left > number.right })
        assertTrue(contained(dhu, dial))
        assertNotNull(l.rectOf(PhoneTarget.Backspace))
        // Keys don't overlap.
        assertTrue(keys[1].rect.left >= keys[0].rect.right && keys[3].rect.top >= keys[0].rect.bottom)
    }

    @Test
    fun keypadStacksOnATallCard() {
        val tall = PixelRect(12, 12, 456, 640)
        val l = PhoneLayout.compute(tall, 1f, PhoneView.Browse(PhoneTab.KEYPAD), rows = 0, scroll = 0)
        val keys = l.hits.filter { it.target is PhoneTarget.Digit }
        val dial = l.rectOf(PhoneTarget.Dial)!!
        assertTrue(keys.all { it.rect.top >= l.number!!.bottom && it.rect.bottom <= dial.top })
        assertTrue(contained(tall, dial))
    }

    @Test
    fun ringingShowsDeclineAndAnswerOnly() {
        val l = PhoneLayout.compute(dhu, 1f, PhoneView.InCall(ringing = true, fullControl = true, keypad = true), 0, 0)
        assertEquals(listOf(PhoneTarget.Decline, PhoneTarget.Answer), l.hits.map { it.target })
        assertTrue(l.hits.all { contained(dhu, it.rect) && it.rect.top >= l.caller!!.bottom })
    }

    @Test
    fun callButtonsDependOnControl() {
        val full = PhoneLayout.compute(dhu, 1f, PhoneView.InCall(ringing = false, fullControl = true, keypad = false), 0, 0)
        assertEquals(listOf(PhoneTarget.Mute, PhoneTarget.CallKeypad, PhoneTarget.HangUp), full.hits.map { it.target })
        val basic = PhoneLayout.compute(dhu, 1f, PhoneView.InCall(ringing = false, fullControl = false, keypad = false), 0, 0)
        assertEquals(listOf(PhoneTarget.HangUp), basic.hits.map { it.target })
        val keypad = PhoneLayout.compute(dhu, 1f, PhoneView.InCall(ringing = false, fullControl = true, keypad = true), 0, 0)
        val hangUp = keypad.rectOf(PhoneTarget.HangUp)!!
        val keys = keypad.hits.filter { it.target is PhoneTarget.Digit }
        assertEquals(12, keys.size)
        assertTrue(keys.all { it.rect.bottom <= hangUp.top && it.rect.top >= keypad.caller!!.bottom })
    }

    @Test
    fun aNoticeHasOnlyItsButton() {
        for (card in listOf(dhu, PixelRect(12, 12, 456, 640), PixelRect(0, 0, 180, 240))) {
            val l = PhoneLayout.compute(card, 1f, PhoneView.Notice, rows = 20, scroll = 0)
            val ok = l.hits.single()
            assertEquals(PhoneTarget.DismissNotice, ok.target)
            assertTrue(contained(card, ok.rect) && contained(card, l.caller!!))
            assertTrue(ok.rect.top >= l.caller!!.bottom)
        }
    }

    @Test
    fun recentsCollapseRepeatedCalls() {
        val rows = listOf(
            RecentCall("1", null, CallKind.MISSED, 5),
            RecentCall("1", null, CallKind.MISSED, 4),
            RecentCall("1", null, CallKind.OUTGOING, 3),
            RecentCall("2", null, CallKind.MISSED, 2),
        )
        val out = PhoneBook.collapse(rows)
        assertEquals(listOf(2, 1, 1), out.map { it.count })
        assertEquals(5L, out.first().timeMs)
    }
}
