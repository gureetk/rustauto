package ca.gureet.rustauto.theme

import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CardMotionTest {
    private val card = PixelRect(100, 12, 688, 456)
    private val tile = PixelRect(300, 200, 64, 64)

    @After
    fun animationsBackOn() {
        Motion.reduced = false
    }

    @Test
    fun slideRisesInAndSinksOut() {
        val m = CardMotion(CardMotion.Style.SLIDE)
        m.sync(true, 0)
        val start = m.motion(0, card, 2f)
        assertEquals(0f, start.alpha, 0f)
        assertEquals((Motion.ENTER_SLIDE_DP * 2f).toInt(), start.dy)
        assertEquals(1f, start.scale, 0f)
        val done = m.motion(Motion.ENTER_MS, card, 2f)
        assertEquals(1f, done.alpha, 0f)
        assertEquals(0, done.dy)

        m.sync(false, 1_000)
        assertTrue(m.running(1_100))
        assertTrue(m.motion(1_100, card, 2f).dy > 0)
        assertFalse(m.visible(1_000 + Motion.EXIT_MS))
    }

    @Test
    fun openedFromATileItGrowsOutOfIt() {
        val m = CardMotion(CardMotion.Style.SLIDE)
        m.openFrom(tile)
        m.sync(true, 0)
        val start = m.motion(0, card, 1f)
        assertTrue(start.scale < 0.2f)
        // Pivot on the card's centre, moved onto the tile's.
        assertEquals(card.left + card.width / 2, start.pivotX)
        assertEquals(332 - (card.left + card.width / 2), start.dx)
        assertTrue(m.running(Motion.ENTER_MS))
        assertFalse(m.running(Motion.ZOOM_MS))

        // The tile is used once: the next opening slides.
        m.sync(false, 1_000)
        m.sync(true, 2_000)
        assertEquals(1f, m.motion(2_000, card, 1f).scale, 0f)
    }

    @Test
    fun theLauncherGrowsFromItsButtonAndLeavesTwoWays() {
        val button = PixelRect(8, 400, 56, 56)
        val m = CardMotion(CardMotion.Style.SCALE)
        m.openFrom(button)
        m.sync(true, 0)
        val start = m.motion(0, card, 1f)
        assertEquals(Motion.OPEN_SCALE, start.scale, 0.001f)
        assertEquals(36, start.pivotX)
        assertEquals(428, start.pivotY)

        // Put away: shrinks.
        m.sync(false, 1_000)
        assertTrue(m.motion(1_100, card, 1f).scale < 1f)

        // An app opened from it: grows as it goes.
        m.sync(true, 2_000)
        m.leaveForApp()
        m.sync(false, 3_000)
        assertTrue(m.motion(3_100, card, 1f).scale > 1f)

        // And the next dismissal shrinks again.
        m.sync(true, 4_000)
        m.sync(false, 5_000)
        assertTrue(m.motion(5_100, card, 1f).scale < 1f)
    }

    @Test
    fun animationsOffOnlyFade() {
        Motion.reduced = true
        val m = CardMotion(CardMotion.Style.SLIDE)
        m.openFrom(tile)
        m.sync(true, 0)
        val mid = m.motion(Motion.REDUCED_MS / 2, card, 1f)
        assertTrue(mid.alpha > 0f && mid.alpha < 1f)
        assertEquals(1f, mid.scale, 0f)
        assertEquals(0, mid.dx)
        assertEquals(0, mid.dy)
    }

    @Test
    fun aFullScreenAppComesOutOfItsPlaceAndGoesBackIntoIt() {
        for (style in CardMotion.Style.entries) {
            val m = CardMotion(style, fullScreen = true)
            m.home = tile
            m.sync(true, 0)
            val start = m.motion(0, card, 1f)
            assertTrue(start.scale < 0.2f)
            assertEquals(332 - start.pivotX, start.dx)
            // Round on the way, solid well before it's there, and square once it is.
            val mid = m.motion(Motion.FULL_SCREEN_MS / 2, card, 1f)
            assertEquals(1f, mid.alpha, 0f)
            assertTrue(mid.clip!!.corner > 0)
            assertEquals(CanvasLayer.LayerMotion.NONE, m.motion(Motion.FULL_SCREEN_MS, card, 1f))

            m.sync(false, 1_000)
            val end = m.motion(1_000 + Motion.FULL_SCREEN_MS - 1, card, 1f)
            assertTrue(end.scale < 0.3f)
            assertTrue(end.alpha < 0.2f)
            assertFalse(m.visible(1_000 + Motion.FULL_SCREEN_MS))
        }
    }

    @Test
    fun aFullScreenAppOpenedFromATileGoesBackHome() {
        val m = CardMotion(CardMotion.Style.SLIDE, fullScreen = true)
        val button = PixelRect(8, 400, 56, 56)
        m.home = button
        m.openFrom(tile)
        m.sync(true, 0)
        assertEquals(332, m.motion(0, card, 1f).let { it.pivotX + it.dx })
        m.sync(false, 1_000)
        val end = m.motion(1_000 + Motion.FULL_SCREEN_MS - 1, card, 1f)
        assertTrue(end.pivotX + end.dx < 100)
    }

    @Test
    fun aFullScreenAppStaysUnderTheOneThatReplacesIt() {
        val m = CardMotion(CardMotion.Style.SLIDE, fullScreen = true)
        m.home = tile
        m.sync(true, 0)
        m.leaveForApp()
        m.sync(false, 1_000)
        assertEquals(CanvasLayer.LayerMotion.NONE, m.motion(1_000 + Motion.FULL_SCREEN_MS - 1, card, 1f))
        assertFalse(m.visible(1_000 + Motion.FULL_SCREEN_MS))
    }

    @Test
    fun turningAroundMidwayDoesNotJump() {
        val m = CardMotion(CardMotion.Style.SLIDE, fullScreen = true)
        m.home = PixelRect(8, 400, 56, 56)
        m.openFrom(tile)
        m.sync(true, 0)
        val before = m.motion(60, card, 1f)
        m.sync(false, 60)
        assertEquals(before, m.motion(60, card, 1f))
    }
}
