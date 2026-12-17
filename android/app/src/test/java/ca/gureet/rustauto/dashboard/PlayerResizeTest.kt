package ca.gureet.rustauto.dashboard

import ca.gureet.rustauto.compositor.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerResizeTest {
    private fun slots(frame: PixelRect, art: PixelRect?, titleDp: Float, showPrevious: Boolean) = PlayerSlots(
        frame = frame,
        style = PlayerStyle.MINI,
        source = null,
        art = art,
        text = PixelRect(frame.left + 80, frame.top, 100, 40),
        progress = null,
        previous = PixelRect(frame.left + 200, frame.top, 48, 48),
        playPause = PixelRect(frame.left + 260, frame.top, 64, 64),
        next = PixelRect(frame.left + 330, frame.top, 48, 48),
        titleDp = titleDp,
        showPrevious = showPrevious,
    )

    private val big = slots(PixelRect(100, 400, 400, 72), PixelRect(104, 404, 64, 64), 20f, showPrevious = true)
    private val small = slots(PixelRect(100, 400, 200, 72), null, 16f, showPrevious = false)

    @Test
    fun endsAreTheTwoPlayers() {
        assertEquals(big, big.towards(small, 0f))
        assertEquals(small, big.towards(small, 1f))
    }

    @Test
    fun halfwayIsInBetweenAndSwitchesTheRest() {
        val half = big.towards(small, 0.5f)
        assertEquals(PixelRect(100, 400, 300, 72), half.frame)
        assertEquals(18f, half.titleDp, 0.001f)
        // Art only one end has, and the buttons, switch halfway.
        assertEquals(null, half.art)
        assertEquals(false, half.showPrevious)
        assertEquals(big.art, big.towards(small, 0.4f).art)
    }
}
