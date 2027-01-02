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
        voiceButton: Boolean = false,
        restartButton: Boolean = false,
    ) = DashboardLayout.compute(width, height, dpi, mode, player, parts, hasMedia, portraitPlayer, voiceButton, restartButton)

    private fun controls(l: DashboardLayout) = l.railButtons.map { it.control }

    private fun assertInside(outer: PixelRect, inner: PixelRect) {
        assertTrue("$inner inside $outer", inner.left >= outer.left && inner.top >= outer.top &&
            inner.right <= outer.right && inner.bottom <= outer.bottom)
    }

    private fun overlaps(a: PixelRect, b: PixelRect) =
        a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top

    @Test
    fun aDockedRailLeavesTheAppTheRestOfTheScreen() {
        for (l in listOf(layout(), layout(width = 800, height = 1000))) {
            val docked = l.docked()
            // Along the whole edge it was near, and as thick as before.
            val bar = if (l.portrait) PixelRect(0, 928, 800, 72) else PixelRect(0, 0, 72, 480)
            assertEquals(bar, docked.rail)
            assertEquals(if (l.portrait) PixelRect(0, 0, 800, 928) else PixelRect(72, 0, 728, 480), l.appArea(fullScreen = true))
            // Its buttons only move across it.
            assertEquals(controls(l), controls(docked))
            l.railButtons.zip(docked.railButtons).forEach { (from, to) ->
                assertInside(docked.rail, to.rect)
                if (l.portrait) assertEquals(from.rect.left, to.rect.left) else assertEquals(from.rect.top, to.rect.top)
            }
            assertInside(docked.rail, docked.clock)
            // The map app keeps what it was told, so its map doesn't move.
            assertEquals(l.map, docked.map)
            assertEquals(l.clear, docked.clear)
        }
    }

    @Test
    fun theRailDocksFromWhereItFloats() {
        val l = layout(width = 800, height = 1000)
        assertEquals(l, l.docked(0f))
        assertEquals(PixelRect(6, 922, 788, 72), l.docked(0.5f).rail)
        // Floating apps stay a margin away from it and the edges.
        assertEquals(PixelRect(12, 12, 776, 892), l.appArea(fullScreen = false))
    }

    @Test
    fun dhuSplitScreenMatchesTheDesign() {
        val l = layout()
        assertFalse(l.portrait)
        assertEquals(DashboardMode.SPLIT, l.mode)
        // Widgets float 12 dp from the edges and from each other.
        assertEquals(PixelRect(12, 12, 72, 456), l.rail)
        assertEquals(PixelRect(84, 0, 440, 480), l.map)
        val player = l.player!!
        assertFalse(player.mini)
        // A third of the screen's width.
        assertEquals(PixelRect(524, 12, 264, 456), player.frame)
        assertEquals(PixelRect(540, 28, 232, 24), player.source)
        assertEquals(PixelRect(572, 62, 167, 167), player.art)
        // Previous, play/pause and next along the bottom, 12 dp apart.
        assertEquals(PixelRect(552, 388, 56, 56), player.previous)
        assertEquals(PixelRect(620, 380, 72, 72), player.playPause)
        assertEquals(PixelRect(704, 388, 56, 56), player.next)
        listOfNotNull(player.source, player.art, player.text, player.progress).forEach { assertInside(player.frame, it) }
        assertTrue(player.progress!!.bottom <= player.playPause.top)
        // The turn card and its tab at the map's top left, the trip card at its bottom left, and the clear map between them.
        assertEquals(PixelRect(96, 12, 280, 152), l.nav.guide)
        assertEquals(PixelRect(96, 12, 280, 112), l.nav.turnCard)
        assertEquals(PixelRect(96, 400, 280, 68), l.nav.eta)
        assertEquals(PixelRect(84, 176, 440, 212), l.clear)
        assertEquals(listOf(Control.MAPS, Control.MUSIC, Control.MESSAGES, Control.TOGGLE, Control.APPS), controls(l))
    }

    @Test
    fun railButtonsAreEvenlySpacedAndCentred() {
        for (l in listOf(layout(), layout(width = 800, height = 760), layout(width = 1920, height = 720, dpi = 240))) {
            val rects = l.railButtons.map { it.rect }
            rects.forEach { assertInside(l.rail, it) }
            // Every button the same size, centred across the pill.
            assertEquals(1, rects.map { it.width to it.height }.toSet().size)
            if (l.portrait) {
                rects.forEach { assertEquals(l.rail.top + (l.rail.height - it.height) / 2, it.top) }
            } else {
                rects.forEach { assertEquals(l.rail.left + (l.rail.width - it.width) / 2, it.left) }
            }
            // The same gap inside each group: maps, music, messages; toggle, exit.
            val gap = (DashboardLayout.RAIL_GAP_DP * l.density).toInt()
            for (group in listOf(rects.take(3), rects.drop(3))) {
                group.zipWithNext().forEach { (a, b) ->
                    val between = if (l.portrait) b.left - a.right else b.top - a.bottom
                    assertEquals(gap, between)
                }
            }
            assertFalse(overlaps(l.clock, rects.first()))
        }
        // Landscape: the clock (with the phone's status under it), the apps centred between it and
        // the end buttons (30 px either side), and the last button as far from the end as the sides.
        val l = layout()
        assertEquals(PixelRect(12, 20, 72, 60), l.clock)
        assertEquals(PixelRect(20, 118, 56, 56), l.railButtons.first().rect)
        assertEquals(l.railButtons[3].rect.top - 8 - 30, l.railButtons[2].rect.bottom)
        assertEquals(l.rail.bottom - 8, l.railButtons.last().rect.bottom)
    }

    @Test
    fun splitScreenPanelStaysOnTheRightWhateverTheSetting() {
        val right = layout()
        for (player in listOf(PlayerPosition.LEFT, PlayerPosition.HIDDEN)) {
            val l = layout(player = player)
            assertEquals(DashboardMode.SPLIT, l.mode)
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
        assertEquals(PixelRect(84, 0, 716, 480), l.map)
        // The rail keeps every button, so split screen is one tap away.
        assertEquals(listOf(Control.MAPS, Control.MUSIC, Control.MESSAGES, Control.TOGGLE, Control.APPS), controls(l))
        // A wide map gets the wider cards, and the clear area beside them, as tall as the map.
        assertEquals(PixelRect(96, 12, 300, 152), l.nav.guide)
        assertEquals(PixelRect(96, 400, 300, 68), l.nav.eta)
        assertEquals(PixelRect(408, 0, 392, 480), l.clear)
    }

    @Test
    fun fullScreenFloatsAMiniPlayerInTheCorner() {
        val l = layout(mode = DashboardMode.FULL)
        assertEquals(PixelRect(84, 0, 716, 480), l.map)
        val mini = l.player!!
        assertTrue(mini.mini)
        assertEquals(PixelRect(388, 396, 400, 72), mini.frame)
        assertEquals(PixelRect(396, 404, 56, 56), mini.art)
        assertInside(mini.frame, mini.previous)
        assertInside(mini.frame, mini.playPause)
        assertInside(mini.frame, mini.next)
        assertTrue(mini.text.right < mini.previous.left)
        assertTrue("title room ${mini.text.width}", mini.text.width >= 140)
        assertFalse(overlaps(l.clear, mini.frame))
        l.nav.cards.forEach { assertFalse(overlaps(l.clear, it)) }
        // The trip card keeps its corner, a little narrower to stay 12 dp clear of the player.
        assertEquals(PixelRect(96, 400, 280, 68), l.nav.eta)
    }

    @Test
    fun theTripCardStandsOnAMiniPlayerThatLeavesNoRoomBesideIt() {
        // The player takes all but 160 dp of this map.
        val l = layout(width = 660, height = 480, mode = DashboardMode.FULL)
        val mini = l.player!!.frame
        val trip = l.nav.eta!!
        assertEquals(mini.top - 12, trip.bottom)
        assertEquals(l.nav.turnCard!!.width, trip.width)
    }

    @Test
    fun fullScreenWithNothingPlayingHasNoMiniPlayer() {
        val l = layout(mode = DashboardMode.FULL, hasMedia = false)
        assertNull(l.player)
    }

    @Test
    fun miniPlayerOnTheLeftHasTheTripCardOnTopOfIt() {
        val l = layout(mode = DashboardMode.FULL, player = PlayerPosition.LEFT)
        val mini = l.player!!.frame
        assertEquals(96, mini.left)
        assertEquals(mini.top - 12, l.nav.eta!!.bottom)
        assertTrue(l.nav.guide!!.bottom < l.nav.eta!!.top)
    }

    @Test
    fun noNavigationLeavesTheWholeMapClear() {
        val l = layout(parts = idle)
        assertTrue(l.nav.cards.isEmpty())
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
        assertEquals(PixelRect(18, 18, 108, 684), l.rail) // the rail doesn't grow
        assertEquals(569, l.player!!.frame.width) // the 300 dp cap, times 1.26
        assertEquals(PixelRect(126, 0, 1207, 720), l.map)
        l.nav.cards.forEach { assertEquals(569, it.width) } // 300 dp, times 1.26
        // The clear area is beside the cards on a map this wide.
        assertEquals(l.nav.guide!!.right + 18, l.clear.left)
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
    fun nearSquarePortraitAreaPutsTheRailAlongTheBottom() {
        // A near-square 800x760 area.
        val l = layout(width = 800, height = 760)
        assertTrue(l.portrait)
        assertEquals(PixelRect(12, 676, 776, 72), l.rail)
        // Split screen: the standard 112 dp music strip 12 dp above the rail, the map above it.
        assertEquals(PixelRect(0, 0, 800, 552), l.map)
        val strip = l.player!!
        assertEquals(PlayerStyle.STRIP, strip.style)
        assertEquals(PixelRect(12, 552, 776, 112), strip.frame)
        assertEquals(PixelRect(24, 564, 88, 88), strip.art)
        assertNull(strip.source)
        assertTrue(strip.progressTimes)
        // Previous, play/pause and next on the right: 52, 64, 52 dp, 8 dp apart.
        assertEquals(PixelRect(588, 582, 52, 52), strip.previous)
        assertEquals(PixelRect(648, 576, 64, 64), strip.playPause)
        assertEquals(PixelRect(720, 582, 52, 52), strip.next)
        assertStripFits(strip)
        // The map is wide enough for the wider card.
        l.nav.cards.forEach {
            assertEquals(377, it.width)
            assertInside(l.map, it)
            assertFalse(overlaps(l.clear, it))
        }
        assertInside(l.map, l.clear)
        assertEquals(listOf(Control.MAPS, Control.MUSIC, Control.MESSAGES, Control.TOGGLE, Control.APPS), controls(l))
        // The clock on the left, the apps centred, toggle and exit on the right.
        assertEquals(PixelRect(20, 676, 64, 72), l.clock)
        assertEquals(PixelRect(308, 684, 56, 56), l.railButtons.first().rect)
        assertEquals(l.rail.right - 8, l.railButtons.last().rect.right)
    }

    private fun assertStripFits(strip: PlayerSlots) {
        val parts = listOfNotNull(strip.source, strip.art, strip.text, strip.progress, strip.previous, strip.playPause, strip.next)
        parts.forEach { assertInside(strip.frame, it) }
        assertTrue(strip.art!!.right <= strip.text.left)
        assertTrue(strip.previous.right <= strip.playPause.left)
        assertTrue(strip.playPause.right <= strip.next.left)
        if (strip.previous.top >= strip.progress!!.bottom) {
            // Buttons under the text (the large strip).
            assertTrue(strip.art!!.right <= strip.previous.left)
        } else {
            assertTrue(strip.text.right <= strip.previous.left)
        }
    }

    @Test
    fun portraitPlayerSizeSetsHowTallTheStripIs() {
        val compact = layout(width = 800, height = 760, portraitPlayer = PortraitPlayerSize.COMPACT)
        assertEquals(PixelRect(0, 0, 800, 584), compact.map)
        val thin = compact.player!!
        assertEquals(PixelRect(12, 584, 776, 80), thin.frame)
        assertEquals(PixelRect(20, 592, 64, 64), thin.art)
        assertEquals(56, thin.playPause.width)
        // Title and artist on one line, and no times under the bar.
        assertTrue(thin.oneLine)
        assertFalse(thin.progressTimes)
        assertEquals(40f, thin.cornerDp)
        assertStripFits(thin)

        val large = layout(width = 800, height = 760, portraitPlayer = PortraitPlayerSize.LARGE)
        assertEquals(PixelRect(0, 0, 800, 456), large.map)
        val tall = large.player!!
        assertEquals(PixelRect(12, 456, 776, 208), tall.frame)
        assertEquals(PixelRect(28, 472, 176, 176), tall.art)
        // The buttons go under the text, centred.
        assertEquals(PixelRect(457, 580, 76, 76), tall.playPause)
        assertEquals(28f, tall.titleDp)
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
        val l = layout(width = 800, height = 760, hasMedia = false)
        assertEquals(PlayerStyle.STRIP, l.player!!.style)
        assertEquals(PixelRect(0, 0, 800, 552), l.map)
    }

    @Test
    fun portraitFullScreenFloatsTheMiniPlayer() {
        val l = layout(width = 800, height = 760, mode = DashboardMode.FULL)
        assertEquals(PixelRect(0, 0, 800, 676), l.map)
        val mini = l.player!!
        assertTrue(mini.mini)
        // 800x760 dp is a bit bigger than the design screen: UI scale 1.26.
        assertEquals(PixelRect(285, 573, 503, 91), mini.frame)
        assertFalse(overlaps(l.clear, mini.frame))

        assertNull(layout(width = 800, height = 760, mode = DashboardMode.FULL, hasMedia = false).player)
    }

    @Test
    fun portraitMiniPlayerFollowsTheSetting() {
        val left = layout(width = 800, height = 760, mode = DashboardMode.FULL, player = PlayerPosition.LEFT).player!!.frame
        assertEquals(12, left.left)
        assertNull(layout(width = 800, height = 760, mode = DashboardMode.FULL, player = PlayerPosition.HIDDEN).player)
        // The setting doesn't move or hide the split-screen strip.
        val hidden = layout(width = 800, height = 760, player = PlayerPosition.HIDDEN).player!!
        assertEquals(PlayerStyle.STRIP, hidden.style)
        assertEquals(PixelRect(12, 552, 776, 112), hidden.frame)
    }

    @Test
    fun railButtonsFitShortScreensByDroppingStartButtons() {
        // 800x480 at 240 dpi is only 320 dp tall.
        val l = layout(dpi = 240, mode = DashboardMode.FULL)
        val buttons = l.railButtons
        assertTrue(Control.APPS in controls(l))
        assertTrue(Control.TOGGLE in controls(l))
        buttons.forEach { assertInside(l.rail, it.rect) }
        for (a in buttons) for (b in buttons) if (a !== b) assertFalse(overlaps(a.rect, b.rect))
        assertFalse(overlaps(l.clock, buttons.first().rect))
    }

    @Test
    fun theRestartPictureButtonFitsTheRailOfA480DpScreen() {
        // The gaps shrink by a dp to make room for it: every other button stays, in the same order.
        val l = layout(restartButton = true)
        assertEquals(
            listOf(Control.MAPS, Control.MUSIC, Control.MESSAGES, Control.RESTART_PICTURE, Control.TOGGLE, Control.APPS),
            controls(l),
        )
        assertEquals(layout().railButtons.last(), l.railButtons.last())
        val rects = l.railButtons.map { it.rect }
        rects.forEach { assertInside(l.rail, it) }
        assertFalse(overlaps(l.clock, rects.first()))
        rects.zipWithNext().forEach { (a, b) -> assertTrue("gap ${b.top - a.bottom}", b.top - a.bottom in 7..9) }
        // Tapping each button's middle finds it, and nothing else.
        for (hit in l.railButtons) {
            val x = hit.rect.left + hit.rect.width / 2
            val y = hit.rect.top + hit.rect.height / 2
            assertEquals(hit.control, l.hitTest(x, y, withPlayer = true, railOnly = true))
        }

        // Along the bottom of a portrait screen too, with the usual gap where there's room.
        val portrait = layout(width = 800, height = 760, restartButton = true)
        assertTrue(portrait.portrait)
        assertEquals(6, portrait.railButtons.size)
        val end = portrait.railButtons.drop(3).map { it.rect }
        end.zipWithNext().forEach { (a, b) -> assertEquals(8, b.left - a.right) }
    }

    @Test
    fun onAShortRailTheOptionalButtonsGoBeforeTheApps() {
        // 480 dp has room for one of the two: the voice button goes first.
        val both = layout(voiceButton = true, restartButton = true)
        assertTrue(Control.RESTART_PICTURE in controls(both))
        assertFalse(Control.VOICE in controls(both))
        assertTrue(Control.VOICE in controls(layout(voiceButton = true)))
        // 440 dp has room for neither, and keeps all the apps.
        assertEquals(
            listOf(Control.MAPS, Control.MUSIC, Control.MESSAGES, Control.TOGGLE, Control.APPS),
            controls(layout(height = 440, voiceButton = true, restartButton = true)),
        )
        // A taller screen has room for everything.
        assertEquals(7, controls(layout(width = 1280, height = 720, voiceButton = true, restartButton = true)).size)
    }

    @Test
    fun hitTestFindsButtonsWithSomeSlop() {
        val l = layout()
        val exit = l.railButtons.first { it.control == Control.APPS }.rect
        assertEquals(Control.APPS, l.hitTest(exit.left + 5, exit.top + 5, withPlayer = true))
        assertEquals(Control.APPS, l.hitTest(exit.left - 6, exit.top + 5, withPlayer = true))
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
    fun stopsShortOfTheMapButtonsSoTheVehicleIsCentredInWhatIsLeft() {
        val clear = PixelRect(408, 0, 392, 480)
        val pill = PixelRect(732, 132, 56, 336)
        assertEquals(PixelRect(408, 0, 312, 480), ClearArea.besidePill(clear, pill, 12))
        assertEquals(clear, ClearArea.besidePill(clear, null, 12))
        // A clear area that ends before the pill, or that the pill would take all of, stays.
        val left = PixelRect(84, 0, 400, 480)
        assertEquals(left, ClearArea.besidePill(left, pill, 12))
        val narrow = PixelRect(725, 0, 75, 480)
        assertEquals(narrow, ClearArea.besidePill(narrow, pill, 12))
    }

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
    fun touchesCoveringTheWholeFrameAreShiftedByTheMargins() {
        // A 1280x720 frame whose visible area is 1200x500, centred.
        val touch = TouchMapping().apply {
            touchWidth = 1280
            touchHeight = 720
            setVideoFrame(1280, 720, 40, 110, 1200, 500)
        }
        assertTrue(touch.touchesIncludeMargins)
        assertEquals(0, touch.mapX(40, 1200))
        assertEquals(0, touch.mapY(110, 500))
        assertEquals(1199, touch.mapX(1239, 1200))
        assertEquals(499, touch.mapY(609, 500))
    }

    @Test
    fun touchesCoveringOnlyTheVisibleAreaAreNotShifted() {
        val touch = TouchMapping().apply {
            touchWidth = 1200
            touchHeight = 500
            setVideoFrame(1280, 720, 40, 110, 1200, 500)
        }
        assertFalse(touch.touchesIncludeMargins)
        assertEquals(40, touch.mapX(40, 1200))
        assertEquals(110, touch.mapY(110, 500))

        // No margins: a frame-sized touch screen is the visible area.
        val full = TouchMapping().apply {
            touchWidth = 1280
            touchHeight = 720
            setVideoFrame(1280, 720, 0, 0, 1280, 720)
        }
        assertFalse(full.touchesIncludeMargins)
        assertEquals(640, full.mapX(640, 1280))
    }

    @Test
    fun theDebugSettingForcesEitherReading() {
        // A 1280x720 video with 1200x500 shown, and a touch screen the size of the shown area.
        val touch = TouchMapping().apply {
            touchWidth = 1200
            touchHeight = 500
            setVideoFrame(1280, 720, 40, 110, 1200, 500)
        }
        assertFalse(touch.touchesIncludeMargins)
        touch.mode = TouchMode.FRAME
        assertTrue(touch.touchesIncludeMargins)
        // Touches are scaled up to the frame, then lose the margins: the frame's middle is the shown area's.
        assertEquals(600, touch.mapX(600, 1200))
        assertEquals(250, touch.mapY(250, 500))
        // The frame's top-left corner is off the shown area.
        assertTrue(touch.mapY(0, 500) < 0)

        // A frame-sized touch screen read as the shown area: scaled, not shifted.
        val frame = TouchMapping().apply {
            touchWidth = 1280
            touchHeight = 720
            setVideoFrame(1280, 720, 40, 110, 1200, 500)
            mode = TouchMode.SHOWN
        }
        assertFalse(frame.touchesIncludeMargins)
        assertEquals(250, frame.mapY(360, 500))
        assertEquals(600, frame.mapX(640, 1200))
    }

    @Test
    fun theCarsOwnPixelsAreUsedAsTheyAre() {
        // A head unit that reports an 1800x750 touch screen but sends
        // shown-area pixels: read as the shown area, a tap at the bottom right
        // lands well up and to the left of the finger.
        val touch = TouchMapping().apply {
            touchWidth = 1800
            touchHeight = 750
            setVideoFrame(1280, 720, 40, 110, 1200, 500)
            mode = TouchMode.SHOWN
        }
        assertEquals(800, touch.mapX(1200, 1200))
        assertEquals(333, touch.mapY(500, 500))

        touch.mode = TouchMode.PIXELS
        assertFalse(touch.touchesIncludeMargins)
        assertEquals(1200, touch.mapX(1200, 1200))
        assertEquals(500, touch.mapY(500, 500))
        assertEquals(0, touch.mapX(0, 1200))
        assertEquals(37, touch.mapY(37, 500))
        // Drawn at another size (not the car's), the shown area still scales.
        assertEquals(300, touch.mapX(600, 600))
        assertEquals(125, touch.mapY(250, 250))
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
