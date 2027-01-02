package ca.gureet.rustauto.messages

import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.dashboard.DashboardLayout
import ca.gureet.rustauto.dashboard.DashboardMode
import ca.gureet.rustauto.dashboard.PlayerPosition
import ca.gureet.rustauto.dashboard.PlayerStyle
import ca.gureet.rustauto.overlay.OverlayParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageLayoutTest {
    private val navigating = OverlayParts(guidance = true, next = true, eta = true)

    private fun dashboard(
        width: Int = 800,
        height: Int = 480,
        dpi: Int = 160,
        mode: DashboardMode = DashboardMode.SPLIT,
        player: PlayerPosition = PlayerPosition.RIGHT,
        hasMedia: Boolean = true,
    ) = DashboardLayout.compute(width, height, dpi, mode, player, navigating, hasMedia)

    private fun assertInside(outer: PixelRect, inner: PixelRect) {
        assertTrue(
            "$inner inside $outer",
            inner.left >= outer.left && inner.top >= outer.top && inner.right <= outer.right && inner.bottom <= outer.bottom,
        )
    }

    private fun overlaps(a: PixelRect, b: PixelRect) =
        a.width > 0 && a.height > 0 && b.width > 0 && b.height > 0 &&
            a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top

    private fun assertBannerParts(b: BannerLayout) {
        assertInside(b.frame, b.avatar)
        assertInside(b.frame, b.read)
        assertInside(b.frame, b.reply)
        assertFalse("read and reply apart", overlaps(b.read, b.reply))
        assertFalse("words clear of read", overlaps(b.text, b.read))
        assertTrue(b.lines >= 1)
    }

    @Test
    fun splitScreenBannerIsACardAboveASmallerMusicCard() {
        val d = dashboard()
        val (shown, banner) = BannerPlacement.place(d, PlayerPosition.RIGHT)
        val before = d.player!!
        val after = shown.player!!
        assertEquals(BannerShape.CARD, banner.shape)
        assertBannerParts(banner)
        // The design's split screen: a 264x178 banner card at the top of the panel's place...
        assertEquals(PixelRect(524, 12, 264, 178), banner.frame)
        assertEquals(2, banner.lines)
        assertEquals(PixelRect(536, 28, 44, 44), banner.avatar)
        assertEquals(PixelRect(536, 130, 156, 48), banner.read)
        assertEquals(PixelRect(700, 130, 76, 48), banner.reply)
        // ...and the music in its own card 12 dp under it, to the panel's bottom.
        assertEquals(PixelRect(524, 202, 264, 266), after.frame)
        assertEquals(before.frame.bottom, after.frame.bottom)
        assertNull(after.source)
        assertEquals(PixelRect(538, 216, 80, 80), after.art)
        assertTrue(after.centreText)
        assertEquals(630, after.text.left)
        assertEquals(PixelRect(538, 310, 236, 4), after.progress)
        assertFalse(after.progressTimes)
        assertEquals(PixelRect(624, 390, 64, 64), after.playPause)
        assertEquals(52, after.previous.width)
        assertEquals(52, after.next.width)
        assertEquals(after.playPause.left - 10, after.previous.right)
        assertEquals(after.playPause.right + 10, after.next.left)
        assertTrue(after.showPrevious)
        for (part in listOfNotNull(after.art, after.text, after.progress, after.previous, after.playPause, after.next)) {
            assertInside(after.frame, part)
        }
        assertFalse(overlaps(banner.frame, after.frame))
        // The map, rail and navigation card are untouched.
        assertEquals(d.map, shown.map)
        assertEquals(d.rail, shown.rail)
        assertEquals(d.nav, shown.nav)
        assertFalse(overlaps(banner.frame, d.map))
    }

    @Test
    fun splitScreenTooShortForTwoCardsIsCoveredWhole() {
        val d = dashboard(width = 800, height = 360)
        val (shown, banner) = BannerPlacement.place(d, PlayerPosition.RIGHT)
        assertEquals(BannerShape.PANEL, banner.shape)
        assertEquals(d.player!!.frame, banner.frame)
        assertNull(shown.player)
        assertBannerParts(banner)
    }

    @Test
    fun avatarInitials() {
        assertEquals("JL", initials("Jordan Lee"))
        assertEquals("JL", initials("  jordan  van  lee "))
        assertEquals("M", initials("Mum"))
        assertEquals("?", initials(""))
        assertEquals("?", initials("🙂"))
        // A number with no name.
        assertEquals("#", initials("+1 234-5678"))
        assertEquals("AB", initials("Anna (2) Bell"))
    }

    @Test
    fun portraitBannerSharesTheStripWithASmallerPlayer() {
        val d = dashboard(width = 720, height = 1080)
        assertTrue(d.portrait)
        assertEquals(PlayerStyle.STRIP, d.player!!.style)
        val (shown, banner) = BannerPlacement.place(d, PlayerPosition.RIGHT)
        val music = shown.player!!
        assertEquals(BannerShape.ROW, banner.shape)
        assertBannerParts(banner)
        assertInside(d.player.frame, banner.frame)
        assertInside(d.player.frame, music.frame)
        assertFalse(overlaps(banner.frame, music.frame))
        assertTrue("music on the right", music.frame.left > banner.frame.left)
        // Art, play/pause and next; no previous, no words, no progress.
        assertFalse(music.showPrevious)
        assertNull(music.progress)
        assertNotNull(music.art)
        assertInside(music.frame, music.playPause)
        assertInside(music.frame, music.next)
        assertFalse(overlaps(music.playPause, music.next))
        assertFalse(overlaps(banner.frame, d.map))
    }

    @Test
    fun fullScreenBannerSitsBesideASmallerMiniPlayer() {
        for (position in listOf(PlayerPosition.RIGHT, PlayerPosition.LEFT)) {
            val d = dashboard(width = 1280, height = 720, mode = DashboardMode.FULL, player = position)
            val mini = d.player!!
            assertTrue(mini.mini)
            val (shown, banner) = BannerPlacement.place(d, position)
            val music = shown.player!!
            assertEquals(BannerShape.ROW, banner.shape)
            assertBannerParts(banner)
            assertInside(d.map, banner.frame)
            assertInside(d.map, music.frame)
            assertFalse(overlaps(banner.frame, music.frame))
            assertFalse(music.showPrevious)
            // In the mini player's corner, at its height.
            assertEquals(mini.frame.top, banner.frame.top)
            assertEquals(mini.frame.bottom, banner.frame.bottom)
            if (position == PlayerPosition.RIGHT) {
                assertEquals(mini.frame.right, music.frame.right)
                assertTrue(banner.frame.right <= music.frame.left)
            } else {
                assertEquals(mini.frame.left, music.frame.left)
                assertTrue(banner.frame.left >= music.frame.right)
            }
            // The hidden previous button takes no taps.
            val previous = music.previous
            assertTrue(shown.hitTest(previous.left, previous.top, withPlayer = true) != ca.gureet.rustauto.dashboard.Control.PREVIOUS)
        }
    }

    @Test
    fun fullScreenBannerNeverCoversTheTripCard() {
        for ((w, h) in listOf(800 to 480, 1280 to 480, 1280 to 720, 800 to 760, 720 to 1080)) {
            for (position in listOf(PlayerPosition.RIGHT, PlayerPosition.LEFT)) for (music in listOf(true, false)) {
                val d = dashboard(width = w, height = h, mode = DashboardMode.FULL, player = position, hasMedia = music)
                val (_, banner) = BannerPlacement.place(d, position)
                val trip = d.nav.eta!!
                assertFalse("${w}x$h $position: $banner over $trip", overlaps(banner.frame, trip))
                assertInside(d.map, banner.frame)
                assertBannerParts(banner)
            }
        }
    }

    @Test
    fun fullScreenBannerWithoutMusicGoesInTheCorner() {
        val right = BannerPlacement.place(dashboard(mode = DashboardMode.FULL, hasMedia = false), PlayerPosition.RIGHT)
        val left = BannerPlacement.place(dashboard(mode = DashboardMode.FULL, hasMedia = false), PlayerPosition.LEFT)
        val map = right.first.map
        assertNull(right.first.player)
        assertInside(map, right.second.frame)
        assertInside(map, left.second.frame)
        assertEquals(map.right - 12, right.second.frame.right)
        assertEquals(map.bottom - 12, right.second.frame.bottom)
        // Beside the trip card, which has the left one.
        assertEquals(left.first.nav.eta!!.right + 12, left.second.frame.left)
        assertBannerParts(right.second)
    }

    @Test
    fun bannerOverTheMediaScreenIsAtTheTop() {
        val area = PixelRect(84, 0, 716, 480)
        val b = BannerPlacement.overMedia(area, density = 1f, uiScale = 1f)
        assertInside(area, b.frame)
        assertEquals(12, b.frame.top)
        assertEquals(area.right - 12, b.frame.right)
        assertBannerParts(b)
    }

    @Test
    fun bannerWithoutReplyGivesReadTheRoom() {
        val (_, card) = BannerPlacement.place(dashboard(), PlayerPosition.RIGHT, canReply = false)
        assertEquals(0, card.reply.width)
        assertEquals(card.frame.width - 2 * 12, card.read.width)
        // Where Reply would be is Read now.
        assertEquals(MessageTarget.BannerRead, card.hitTest(card.read.right - 2, card.read.top + 2, 8))
        val (_, row) = BannerPlacement.place(dashboard(mode = DashboardMode.FULL, hasMedia = false), PlayerPosition.RIGHT, canReply = false)
        assertEquals(0, row.reply.width)
        assertEquals(row.frame.right - 12, row.read.right)
        assertBannerParts(row)
        for (x in row.frame.left until row.frame.right step 4) {
            assertTrue(row.hitTest(x, row.frame.top + row.frame.height / 2, 8) != MessageTarget.BannerReply)
        }
    }

    @Test
    fun threadWithoutReplyHasNoReplyButton() {
        val l = MessageLayout.compute(dashboard(), MessageView.Thread("a"), canMarkRead = false, canReply = false)
        assertNull(l.rectOf(MessageTarget.Reply))
        assertNull(l.rectOf(MessageTarget.MarkRead))
        val read = l.rectOf(MessageTarget.ReadAloud)!!
        assertEquals(l.frame.width - 2 * 16, read.width)
        assertTargetsApart(l)
    }

    @Test
    fun bannerHitTest() {
        val (_, b) = BannerPlacement.place(dashboard(), PlayerPosition.RIGHT)
        assertEquals(MessageTarget.BannerRead, b.hitTest(b.read.left + 2, b.read.top + 2, 0))
        assertEquals(MessageTarget.BannerReply, b.hitTest(b.reply.left + 2, b.reply.top + 2, 0))
        assertEquals(MessageTarget.BannerOpen, b.hitTest(b.avatar.left + 2, b.avatar.top + 2, 0))
        assertNull(b.hitTest(b.frame.left - 20, b.frame.top, 0))
    }

    private fun assertTargetsApart(l: MessageLayout) {
        val rects = l.targets.map { it.second }.distinct()
        for (i in rects.indices) for (j in i + 1 until rects.size) {
            assertFalse("${rects[i]} and ${rects[j]}", overlaps(rects[i], rects[j]))
        }
        for ((_, r) in l.targets) assertInside(l.frame, r)
    }

    /** The music's side of the screen: right of the map, or between the map and the rail. */
    private fun musicSide(d: DashboardLayout): PixelRect = if (d.portrait) {
        PixelRect(0, d.map.bottom, d.width, d.rail.top - d.map.bottom)
    } else {
        PixelRect(d.map.right, 0, d.width - d.map.right, d.height)
    }

    @Test
    fun landscapePanelCoversTheMusicColumnNotTheRail() {
        val d = dashboard()
        val l = MessageLayout.compute(d, MessageView.Thread("a"))
        assertTrue(l.frame.left >= d.rail.right)
        assertNotNull(l.column)
        assertInside(l.column!!, musicSide(d))
        assertEquals(l.column, l.covered)
        // Wider than the music panel, but the map keeps a strip.
        assertTrue(l.frame.width > d.player!!.frame.width)
        assertTrue(l.covered!!.left > d.rail.right + 100)
        assertNotNull(l.rectOf(MessageTarget.ReadAloud))
        assertNotNull(l.rectOf(MessageTarget.Reply))
        assertNotNull(l.rectOf(MessageTarget.MarkRead))
        assertTargetsApart(l)
        val bubbles = l.bubbles!!
        assertTrue(bubbles.height > 100)
        assertTrue(bubbles.bottom <= l.rectOf(MessageTarget.ReadAloud)!!.top)
    }

    @Test
    fun markReadOnlyWhenTheAppAllowsIt() {
        val l = MessageLayout.compute(dashboard(), MessageView.Thread("a"), canMarkRead = false)
        assertNull(l.rectOf(MessageTarget.MarkRead))
        assertTargetsApart(l)
    }

    @Test
    fun fullScreenPanelFloatsOverTheMap() {
        val d = dashboard(width = 1280, height = 720, mode = DashboardMode.FULL)
        val l = MessageLayout.compute(d, MessageView.Thread("a"))
        assertNull(l.column)
        assertInside(d.map, l.frame)
        assertEquals(l.frame, l.covered)
        assertTargetsApart(l)
    }

    @Test
    fun portraitPanelRisesAboveTheRail() {
        val d = dashboard(width = 720, height = 1080)
        val l = MessageLayout.compute(d, MessageView.Thread("a"))
        assertTrue(l.frame.bottom <= d.rail.top)
        assertInside(l.column!!, musicSide(d))
        assertTrue(l.stackedButtons)
        assertTargetsApart(l)
    }

    @Test
    fun repliesShowSuggestionsAndQuickReplies() {
        val l = MessageLayout.compute(dashboard(width = 1280, height = 720), MessageView.Replies("a"), suggestions = 3, replies = 4)
        assertEquals(2, l.labels.size)
        assertEquals(3, l.targets.count { it.first is MessageTarget.Suggestion })
        assertEquals(4, l.targets.count { it.first is MessageTarget.QuickReply })
        assertTargetsApart(l)
    }

    @Test
    fun repliesThatDontFitAreLeftOut() {
        val l = MessageLayout.compute(dashboard(), MessageView.Replies("a"), suggestions = 0, replies = 6)
        val shown = l.targets.count { it.first is MessageTarget.QuickReply }
        assertTrue(shown in 1..6)
        assertTargetsApart(l)
    }

    @Test
    fun sendingHasUndoOnTheBackButtonAndTheBar() {
        val l = MessageLayout.compute(dashboard(), MessageView.Sending("a", "On my way"))
        val undos = l.targets.filter { it.first == MessageTarget.Undo }.map { it.second }
        assertEquals(2, undos.size)
        assertEquals(l.back, undos.first())
        assertInside(l.sendingBar!!, undos.last())
    }

    @Test
    fun inboxRowsFitThePanel() {
        val l = MessageLayout.compute(dashboard(), MessageView.Inbox(), rows = 12)
        val rows = l.targets.filter { it.first is MessageTarget.Row }
        assertTrue(rows.isNotEmpty() && rows.size < 12)
        assertNotNull(l.rectOf(MessageTarget.MarkAllRead))
        assertTargetsApart(l)
        val empty = MessageLayout.compute(dashboard(), MessageView.Inbox(), rows = 0)
        assertNull(empty.rectOf(MessageTarget.MarkAllRead))
    }

    @Test
    fun panelHitTestTakesEveryFingerOnIt() {
        val l = MessageLayout.compute(dashboard(), MessageView.Thread("a"))
        val reply = l.rectOf(MessageTarget.Reply)!!
        assertEquals(MessageTarget.Reply, l.hitTest(reply.left + 4, reply.top + 4, 8))
        val bubbles = l.bubbles!!
        assertEquals(MessageTarget.Panel, l.hitTest(bubbles.left + 4, bubbles.top + 40, 8))
        // The column's margin too, in split screen.
        assertEquals(MessageTarget.Panel, l.hitTest(l.column!!.left + 1, 2, 0))
        assertNull(l.hitTest(l.column.left - 10, 200, 0))
    }

    @Test
    fun aFullScreenPanelFillsTheAppsAreaAndLeavesTheMapAlone() {
        for (d in listOf(dashboard(), dashboard(width = 800, height = 1000))) {
            val l = MessageLayout.compute(d, MessageView.Inbox(), rows = 3, fullScreen = true)
            assertEquals(d.appArea(fullScreen = true), l.frame)
            assertNull(l.column)
            assertNull(l.covered)
            l.targets.forEach { (_, rect) -> assertInside(l.frame, rect) }
        }
    }
}
