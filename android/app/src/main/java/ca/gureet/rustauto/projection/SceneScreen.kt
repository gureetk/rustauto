package ca.gureet.rustauto.projection

import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.theme.CarTheme

/**
 * One of rustauto's screens on the car screen: it takes the finger that
 * lands on it, until the finger lifts, and draws itself. Coordinates are
 * visible-area pixels, times `SystemClock.uptimeMillis()`. Main thread only.
 */
interface SceneScreen {
    /** Day or night colours, set by the scene before it renders. */
    var theme: CarTheme

    /** A finger went down at ([x], [y]). Returns whether it's this screen's; the rest of its moves then go to [onTouch]. */
    fun press(x: Int, y: Int, timeMs: Long): Boolean

    /** The finger that [press] took moved or came up ([ca.gureet.rustauto.dashboard.TouchMapping]'s actions). */
    fun onTouch(action: Int, x: Int, y: Int, timeMs: Long)

    /** Forgets the finger (a second one landed, or something opened over it). */
    fun cancel()

    /** Hands the painter what to draw now. */
    fun render()

    /** The session is ending. */
    fun stop()
}

/** A screen that opens as a card over everything but the rail; one is open at a time. */
interface SceneCard : SceneScreen {
    val isOpen: Boolean

    /** Lays the card out in [area]; [density] is pixels per dp and [scale] the dashboard's UI scale. */
    fun place(area: PixelRect, density: Float, scale: Float)
}
