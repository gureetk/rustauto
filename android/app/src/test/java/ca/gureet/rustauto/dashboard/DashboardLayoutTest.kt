package ca.gureet.rustauto.dashboard

import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.overlay.OverlayParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardLayoutTest {
    private val navigating = OverlayParts(guidance = true, next = true, eta = true)
    private val idle = OverlayParts(guidance = false)

    private fun layout(
        width: Int = 800,
        height: Int = 480,
        dpi: Int = 160,
        mode: DashboardMode = DashboardMode.SPLIT,
        player: PlayerPosition = PlayerPosition.RIGHT,
        parts: OverlayParts = navigating,
        hasMedia: Boolean = true,
        portraitPlayer: PortraitPlayerSize = PortraitPlayerSize.STANDARD,
    ) = DashboardLayout.compute(width, height, dpi, mode, player, parts, hasMedia, portraitPlayer)

    private fun controls(l: DashboardLayout) = l.railButtons.map { it.control }

    private fun assertInside(outer: PixelRect, inner: PixelRect) {
        assertTrue("$inner inside $outer", inner.left >= outer.left && inner.top >= outer.top &&
            inner.right <= outer.right && inner.bottom <= outer.bottom)
    }

    private fun overlaps(a: PixelRect, b: PixelRect) =
        a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top

    @Test
    fun dhuSplitScreenMatchesTheDesign() {
        val l = layout()
        assertFalse(l.portrait)
        assertEquals(DashboardMode.SPLIT, l.mode)
        assertEquals(PixelRect(0, 0, 76, 480), l.rail)
        // 35% of the 724 px beside the rail is 253 px of panel, with 8 px either side.
        assertEquals(PixelRect(531, 0, 269, 480), l.playerColumn)
        assertEquals(PixelRect(76, 0, 455, 480), l.map)
        val player = l.player!!
        assertFalse(player.mini)
        assertEquals(PixelRect(539, 8, 253, 464), player.frame)
        assertNotNull(player.art)
        assertInside(player.frame, player.previous)
        assertInside(player.frame, player.playPause)
        assertInside(player.frame, player.next)
        assertInside(player.frame, player.art!!)
        // Previous, play/pause and next in a row, with room between them.
        assertTrue(player.previous.right < player.playPause.left)
        assertTrue(player.playPause.right < player.next.left)
        // Compact nav card in the map's corner; clear map under it.
        assertEquals(PixelRect(84, 8, 231, 92), l.nav.turnCard)
        assertEquals(PixelRect(76, 176, 455, 304), l.clear)
        assertEquals(listOf(Control.MAPS, Control.MUSIC, Control.MESSAGES, Control.TOGGLE, Control.EXIT), controls(l))
    }

    @Test
    fun splitScreenPanelStaysOnTheRightWhateverTheSetting() {
        val right = layout()
        for (player in listOf(PlayerPosition.LEFT, PlayerPosition.HIDDEN)) {
            val l = layout(player = player)
            assertEquals(DashboardMode.SPLIT, l.mode)
            assertEquals(right.playerColumn, l.playerColumn)
            assertEquals(right.player, l.player)
            assertEquals(right.map, l.map)
            assertEquals(right.clear, l.clear)
        }
    }

    @Test
    fun hiddenMiniPlayerGivesTheFullScreenMapEverything() {
        val l = layout(mode = DashboardMode.FULL, player = PlayerPosition.HIDDEN)
        assertEquals(DashboardMode.FULL, l.mode)
        assertNull(l.player)
        assertNull(l.playerColumn)
        assertEquals(PixelRect(76, 0, 724, 480), l.map)
        // The rail keeps every button, so split screen is one tap away.
        assertEquals(listOf(Control.MAPS, Control.MUSIC, Control.MESSAGES, Control.TOGGLE, Control.EXIT), controls(l))
        // A wide map gets the full-size card, and the clear area beside it.
        assertEquals(272, l.nav.turnCard!!.width)
        assertEquals(PixelRect(364, 0, 436, 480), l.clear)
    }

    @Test
    fun fullScreenFloatsAMiniPlayerInTheCorner() {
        val l = layout(mode = DashboardMode.FULL)
        assertEquals(PixelRect(76, 0, 724, 480), l.map)
        val mini = l.player!!
        assertTrue(mini.mini)
        assertEquals(PixelRect(392, 400, 400, 72), mini.frame)
        assertInside(mini.frame, mini.previous)
        assertInside(mini.frame, mini.playPause)
        assertInside(mini.frame, mini.next)
        assertTrue(mini.text.right < mini.previous.left)
        assertTrue("title room ${mini.text.width}", mini.text.width >= 140)
        assertFalse(overlaps(l.clear, mini.frame))
        assertFalse(overlaps(l.clear, l.nav.bounds!!))
    }

    @Test
    fun fullScreenWithNothingPlayingHasNoMiniPlayer() {
        val l = layout(mode = DashboardMode.FULL, hasMedia = false)
        assertNull(l.player)
    }

    @Test
    fun miniPlayerOnTheLeftStaysClearOfTheNavCard() {
        val l = layout(mode = DashboardMode.FULL, player = PlayerPosition.LEFT)
        val mini = l.player!!.frame
        assertEquals(84, mini.left)
        val card = l.nav.bounds!!
        assertTrue("card $card above mini player $mini", card.bottom <= mini.top - 8)
    }

    @Test
    fun noNavigationLeavesTheWholeMapClear() {
        val l = layout(parts = idle)
        assertNull(l.nav.bounds)
        assertEquals(l.map, l.clear)
    }

    @Test
    fun uiScaleGrowsWithTheScreenWithinLimits() {
        assertEquals(1f, DashboardLayout.uiScale(800f, 480f), 0.001f)
        // A wide 1920x720 screen at 240 dpi.
        assertEquals(1.265f, DashboardLayout.uiScale(1280f, 480f), 0.001f)
        // A big 1280x720 screen at 160 dpi hits the cap.
        assertEquals(DashboardLayout.MAX_UI_SCALE, DashboardLayout.uiScale(1280f, 720f), 0.001f)
        // Smaller screens don't shrink below the design size.
        assertEquals(1f, DashboardLayout.uiScale(533f, 320f), 0.001f)
    }

    @Test
    fun wideScreensGrowThePlayerAndCardInProportion() {
        // 1920x720 at 240 dpi is 1280x480 dp: UI scale 1.26.
        val l = layout(width = 1920, height = 720, dpi = 240)
        assertFalse(l.portrait)
        assertEquals(114, l.rail.width) // the rail doesn't grow
        assertEquals(569, l.player!!.frame.width) // the 300 dp cap, times 1.26
        assertEquals(1213, l.map.width)
        assertEquals(516, l.nav.turnCard!!.width) // 272 dp, times 1.26
        // The clear area is beside the card on a map this wide.
        assertEquals(l.nav.bounds!!.right + 12, l.clear.left)
        assertEquals(720, l.clear.height)

        val full = layout(width = 1920, height = 720, dpi = 240, mode = DashboardMode.FULL)
        val mini = full.player!!
        assertEquals(759, mini.frame.width) // 400 dp, times 1.26
        assertEquals(137, mini.frame.height)
        assertEquals(full.uiScale, mini.scale)
        assertInside(mini.frame, mini.previous)
        assertInside(mini.frame, mini.playPause)
        assertInside(mini.frame, mini.next)
        assertFalse(overlaps(full.clear, mini.frame))
    }

    @Test
    fun volvoPortraitAreaPutsTheRailAlongTheBottom() {
        // About 768x740 of the Volvo's 768x1024 screen.
        val l = layout(width = 768, height = 740)
        assertTrue(l.portrait)
        assertEquals(PixelRect(0, 668, 768, 72), l.rail)
        // Split screen: the standard 112 px music strip above the rail, the map above it.
        assertEquals(PixelRect(0, 540, 768, 128), l.playerColumn)
        assertEquals(PixelRect(0, 0, 768, 540), l.map)
        val strip = l.player!!
        assertEquals(PlayerStyle.STRIP, strip.style)
        assertEquals(PixelRect(8, 548, 752, 112), strip.frame)
        assertEquals(PixelRect(20, 560, 88, 88), strip.art)
        assertNull(strip.source)
        assertTrue(strip.progressTimes)
        // Previous, play/pause and next on the right: 48, 64, 48 px.
        assertEquals(PixelRect(564, 580, 48, 48), strip.previous)
        assertEquals(PixelRect(624, 572, 64, 64), strip.playPause)
        assertEquals(PixelRect(700, 580, 48, 48), strip.next)
        assertStripFits(strip)
        // The map is wide enough for the full-size card.
        assertEquals(331, l.nav.turnCard!!.width)
        assertInside(l.map, l.nav.bounds!!)
        assertInside(l.map, l.clear)
        assertFalse(overlaps(l.clear, l.nav.bounds!!))
        assertEquals(listOf(Control.MAPS, Control.MUSIC, Control.MESSAGES, Control.TOGGLE, Control.EXIT), controls(l))
        l.railButtons.forEach { assertInside(l.rail, it.rect) }
    }

    private fun assertStripFits(strip: PlayerSlots) {
        val parts = listOfNotNull(strip.source, strip.art, strip.text, strip.progress, strip.previous, strip.playPause, strip.next)
        parts.forEach { assertInside(strip.frame, it) }
        assertTrue(strip.art!!.right <= strip.text.left)
        assertTrue(strip.text.right <= strip.previous.left)
        assertTrue(strip.previous.right <= strip.playPause.left)
        assertTrue(strip.playPause.right <= strip.next.left)
    }

    @Test
    fun portraitPlayerSizeSetsHowTallTheStripIs() {
        val compact = layout(width = 768, height = 740, portraitPlayer = PortraitPlayerSize.COMPACT)
        assertEquals(PixelRect(0, 0, 768, 572), compact.map)
        val thin = compact.player!!
        assertEquals(PixelRect(8, 580, 752, 80), thin.frame)
        assertEquals(64, thin.art!!.width)
        assertEquals(56, thin.playPause.width)
        // Too thin for the times under the bar.
        assertFalse(thin.progressTimes)
        assertStripFits(thin)

        val large = layout(width = 768, height = 740, portraitPlayer = PortraitPlayerSize.LARGE)
        assertEquals(PixelRect(0, 0, 768, 444), large.map)
        val tall = large.player!!
        assertEquals(PixelRect(8, 452, 752, 208), tall.frame)
        assertEquals(176, tall.art!!.width)
        assertEquals(76, tall.playPause.width)
        assertNotNull(tall.source)
        assertTrue(tall.progressTimes)
        assertStripFits(tall)
    }

    @Test
    fun portraitStripIsDrawnAtItsDesignSize() {
        // A bigger, denser screen: the strip is 112 dp, not grown with the UI scale.
        val l = layout(width = 1080, height = 1200, dpi = 240)
        assertTrue(l.uiScale > 1f)
        assertEquals(168, l.player!!.frame.height) // 112 dp at 1.5x
        assertEquals(1f, l.player!!.scale)
        assertStripFits(l.player!!)
    }

    @Test
    fun portraitStripShowsEvenWithNothingPlaying() {
        val l = layout(width = 768, height = 740, hasMedia = false)
        assertEquals(PlayerStyle.STRIP, l.player!!.style)
        assertEquals(PixelRect(0, 0, 768, 540), l.map)
    }

    @Test
    fun portraitFullScreenFloatsTheMiniPlayer() {
        val l = layout(width = 768, height = 740, mode = DashboardMode.FULL)
        assertNull(l.playerColumn)
        assertEquals(PixelRect(0, 0, 768, 668), l.map)
        val mini = l.player!!
        assertTrue(mini.mini)
        // 768x740 dp is a bit bigger than the design screen: UI scale 1.22.
        assertEquals(PixelRect(273, 572, 487, 88), mini.frame)
        assertFalse(overlaps(l.clear, mini.frame))

        assertNull(layout(width = 768, height = 740, mode = DashboardMode.FULL, hasMedia = false).player)
    }

    @Test
    fun portraitMiniPlayerFollowsTheSetting() {
        val left = layout(width = 768, height = 740, mode = DashboardMode.FULL, player = PlayerPosition.LEFT).player!!.frame
        assertEquals(8, left.left)
        assertNull(layout(width = 768, height = 740, mode = DashboardMode.FULL, player = PlayerPosition.HIDDEN).player)
        // The setting doesn't move or hide the split-screen strip.
        val hidden = layout(width = 768, height = 740, player = PlayerPosition.HIDDEN).player!!
        assertEquals(PlayerStyle.STRIP, hidden.style)
        assertEquals(PixelRect(8, 548, 752, 112), hidden.frame)
    }

    @Test
    fun railButtonsFitShortScreensByDroppingStartButtons() {
        // 800x480 at 240 dpi is only 320 dp tall.
        val l = layout(dpi = 240, mode = DashboardMode.FULL)
        val buttons = l.railButtons
        assertTrue(Control.EXIT in controls(l))
        assertTrue(Control.TOGGLE in controls(l))
        buttons.forEach { assertInside(l.rail, it.rect) }
        for (a in buttons) for (b in buttons) if (a !== b) assertFalse(overlaps(a.rect, b.rect))
        assertFalse(overlaps(l.clock, buttons.first().rect))
    }

    @Test
    fun hitTestFindsButtonsWithSomeSlop() {
        val l = layout()
        val exit = l.railButtons.first { it.control == Control.EXIT }.rect
        assertEquals(Control.EXIT, l.hitTest(exit.left + 5, exit.top + 5, withPlayer = true))
        assertEquals(Control.EXIT, l.hitTest(exit.left - 6, exit.top + 5, withPlayer = true))
        assertNull(l.hitTest(exit.left - 20, exit.top + 5, withPlayer = true))

        val play = l.player!!.playPause
        val centre = play.left + play.width / 2 to play.top + play.height / 2
        assertEquals(Control.PLAY_PAUSE, l.hitTest(centre.first, centre.second, withPlayer = true))
        // With nothing playing, the panel's buttons are off; the panel opens the media screen.
        assertEquals(Control.OPEN_PLAYER, l.hitTest(centre.first, centre.second, withPlayer = false))
        val previous = l.player!!.previous
        assertEquals(Control.PREVIOUS, l.hitTest(previous.left + 4, previous.top + 4, withPlayer = true))
        // The map itself isn't rustauto's to handle.
        assertNull(l.hitTest(300, 300, withPlayer = true))
    }

    @Test
    fun tappingThePlayerOutsideItsButtonsOpensTheMediaScreen() {
        val split = layout()
        val panel = split.player!!
        val art = panel.art!!
        assertEquals(Control.OPEN_PLAYER, split.hitTest(art.left + art.width / 2, art.top + art.height / 2, withPlayer = true))
        // The buttons still win inside the panel.
        val next = panel.next
        assertEquals(Control.NEXT, split.hitTest(next.left + next.width / 2, next.top + next.height / 2, withPlayer = true))

        val full = layout(mode = DashboardMode.FULL)
        val mini = full.player!!
        assertTrue(mini.mini)
        val text = mini.text
        assertEquals(Control.OPEN_PLAYER, full.hitTest(text.left + 4, text.top + text.height / 2, withPlayer = true))
        // A mini player that isn't shown (nothing playing) takes no taps.
        assertNull(full.hitTest(text.left + 4, text.top + text.height / 2, withPlayer = false))
    }

    @Test
    fun railOnlyIgnoresThePlayerUnderTheMediaScreen() {
        val l = layout()
        val play = l.player!!.playPause
        assertNull(l.hitTest(play.left + 4, play.top + 4, withPlayer = true, railOnly = true))
        val music = l.railButtons.first { it.control == Control.MUSIC }.rect
        assertEquals(Control.MUSIC, l.hitTest(music.left + 4, music.top + 4, withPlayer = true, railOnly = true))
    }

    @Test
    fun tinyScreensDoNotCrashOrProduceEmptyAreas() {
        for ((w, h) in listOf(16 to 16, 100 to 60, 60 to 100)) {
            for (mode in DashboardMode.entries) for (player in PlayerPosition.entries) {
                for (size in PortraitPlayerSize.entries) {
                    val l = DashboardLayout.compute(w, h, 640, mode, player, navigating, hasMedia = true, portraitPlayer = size)
                    assertTrue(l.clear.width >= 1 && l.clear.height >= 1)
                    assertTrue(l.map.width >= 1 && l.map.height >= 1)
                }
            }
        }
    }
}

class ClearAreaTest {
    @Test
    fun picksTheBiggerOfBesideAndBelow() {
        val map = PixelRect(0, 0, 800, 480)
        // A tall card on the left: beside it wins.
        assertEquals(PixelRect(308, 0, 492, 480), ClearArea.largest(map, listOf(PixelRect(8, 8, 292, 400)), 8))
        // A wide short card on top: below it wins.
        assertEquals(PixelRect(0, 108, 800, 372), ClearArea.largest(map, listOf(PixelRect(8, 8, 700, 92)), 8))
    }

    @Test
    fun avoidsTwoCardsAtOnce() {
        val map = PixelRect(0, 0, 724, 480)
        val card = PixelRect(8, 8, 272, 188)
        val mini = PixelRect(380, 400, 336, 72)
        val clear = ClearArea.largest(map, listOf(card, mini), 8)
        assertEquals(PixelRect(288, 0, 436, 392), clear)
    }
}

class TouchMappingTest {
    private val buttons = mapOf(Control.EXIT to PixelRect(10, 10, 50, 50))
    private fun hit(x: Int, y: Int): Control? =
        buttons.entries.firstOrNull { (_, r) -> x in r.left until r.right && y in r.top until r.bottom }?.key

    @Test
    fun pressAndReleaseOnTheSameButtonIsATap() {
        val touch = TouchMapping()
        assertNull(touch.onTouch(0, 20, 20, 800, 480, ::hit))
        assertEquals(Control.EXIT, touch.pressed)
        assertEquals(Control.EXIT, touch.onTouch(1, 25, 25, 800, 480, ::hit))
        assertNull(touch.pressed)
    }

    @Test
    fun slidingOffTheButtonCancelsTheTap() {
        val touch = TouchMapping()
        touch.onTouch(0, 20, 20, 800, 480, ::hit)
        touch.onTouch(2, 300, 300, 800, 480, ::hit)
        assertNull(touch.pressed)
        assertNull(touch.onTouch(1, 20, 20, 800, 480, ::hit))
    }

    @Test
    fun touchCoordinatesScaleToTheVisibleArea() {
        val touch = TouchMapping().apply {
            touchWidth = 1600
            touchHeight = 960
        }
        // (40, 40) on a 1600x960 touch screen is (20, 20) on an 800x480 area.
        touch.onTouch(0, 40, 40, 800, 480, ::hit)
        assertEquals(Control.EXIT, touch.pressed)
        assertEquals(400, TouchMapping.scale(800, 1600, 800))
        assertEquals(123, TouchMapping.scale(123, 0, 800))
    }

    @Test
    fun otherFingersAndUnknownActionsAreIgnored() {
        val touch = TouchMapping()
        assertNull(touch.onTouch(5, 20, 20, 800, 480, ::hit))
        assertNull(touch.onTouch(6, 20, 20, 800, 480, ::hit))
        assertNull(touch.pressed)
        assertNull(touch.onTouch(1, 20, 20, 800, 480, ::hit))
    }
}
