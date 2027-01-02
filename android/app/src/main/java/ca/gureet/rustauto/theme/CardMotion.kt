package ca.gureet.rustauto.theme

import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.compositor.RoundedRect
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * How one of rustauto's full-screen cards (the media screen, the app
 * launcher, the phone) comes and goes. It moves the whole layer on the GPU,
 * so nothing is repainted for it; while it goes out the painter keeps the
 * last frame's pixels ([CanvasLayer.Painter.lingering]).
 *
 * - [Style.SLIDE] (the media screen and the phone) fades in and rises
 *   [Motion.ENTER_SLIDE_DP], and fades out and sinks [Motion.EXIT_SLIDE_DP].
 *   Opened from a launcher tile ([openFrom]) it instead grows out of the
 *   tile's icon over [Motion.ZOOM_MS], as phones open apps.
 * - [Style.SCALE] (the launcher) fades in growing from [Motion.OPEN_SCALE]
 *   about [openFrom]'s centre (the rail's apps button), and goes out
 *   shrinking to [Motion.DISMISS_SCALE], or growing to
 *   [Motion.LAUNCH_SCALE] when an app opens from it ([leaveForApp]).
 *
 * With [fullScreen] (the full screen apps setting) either style zooms: out of
 * [openFrom]'s rectangle, or else [home], and back into [home]. One that
 * another app replaces ([leaveForApp]) stays put under it until it's covered.
 *
 * With the phone's animations off, both only fade, over [Motion.REDUCED_MS].
 * [home], [openFrom] and [leaveForApp] are for the main thread, before it shows or
 * hides the card; everything else is for the GL thread.
 */
class CardMotion(private val style: Style, private val fullScreen: Boolean = false) {
    enum class Style { SLIDE, SCALE }

    private val nextOrigin = AtomicReference<PixelRect?>(null)

    @Volatile
    private var nextLaunch = false

    /** Where the card comes from and goes back to in full screen: its button on the dock, or the music player. */
    @Volatile
    var home: PixelRect? = null

    private val appearance = if (fullScreen) Appearance.fullScreen() else Appearance()

    /** What the card coming in grows from, or its scale's pivot. */
    private var origin: PixelRect? = null

    /** The card is going out because an app opened from it. */
    private var launching = false

    /** In (or on its way in). */
    val shown: Boolean get() = appearance.shown

    /** The next time the card opens, it comes from [rect] (a tile, or the button that opened it); null for the usual way. */
    fun openFrom(rect: PixelRect?) {
        nextOrigin.set(rect)
    }

    /** The next time the card closes, it's because an app opened from it. */
    fun leaveForApp() {
        nextLaunch = true
    }

    /** Starts coming in or going out at [nowMs] when [wanted] changes. */
    fun sync(wanted: Boolean, nowMs: Long) {
        if (wanted == appearance.shown) return
        if (wanted) {
            val from = nextOrigin.getAndSet(null)
            // Turning around midway keeps its place, so it never jumps.
            if (!fullScreen) origin = from else if (!appearance.running(nowMs) || origin == null) origin = from ?: home
            nextLaunch = false
            launching = false
            val zooming = !fullScreen && style == Style.SLIDE && origin != null
            if (zooming) appearance.show(nowMs, Motion.ZOOM_MS) else appearance.show(nowMs)
        } else {
            launching = nextLaunch
            nextLaunch = false
            if (fullScreen && !appearance.running(nowMs)) origin = home
            appearance.hide(nowMs)
        }
    }

    /** Still moving at [nowMs]. */
    fun running(nowMs: Long): Boolean = appearance.running(nowMs)

    /** Showing anything at all at [nowMs]: in, or not yet faded out. */
    fun visible(nowMs: Long): Boolean = appearance.shown || appearance.value(nowMs) > 0f

    /**
     * The layer's motion at [nowMs] for a card drawn at [card] (in the
     * layer's pixels), [unit] pixels per dp.
     */
    fun motion(nowMs: Long, card: PixelRect?, unit: Float): CanvasLayer.LayerMotion {
        val value = appearance.value(nowMs)
        if (fullScreen && launching && appearance.running(nowMs)) return CanvasLayer.LayerMotion.NONE
        if (!appearance.running(nowMs) || card == null || Motion.reduced) return CanvasLayer.LayerMotion(value)
        val cx = card.left + card.width / 2
        val cy = card.top + card.height / 2
        val from = origin
        return when {
            from != null && (fullScreen || style == Style.SLIDE && appearance.shown) -> {
                val z = Motion.zoom(from, card, value)
                val move = CanvasLayer.LayerMotion(value, z.dx.roundToInt(), z.dy.roundToInt(), z.scale, cx, cy)
                if (!fullScreen) return move
                // Its corners are round on the way and square once it fills the screen.
                val corner = (unit * CORNER_DP * (1f - value) / z.scale).roundToInt()
                move.copy(
                    alpha = (value / Motion.FULL_SCREEN_SOLID_AT).coerceAtMost(1f),
                    clip = RoundedRect(card, corner.coerceAtMost(minOf(card.width, card.height) / 2)),
                )
            }
            style == Style.SCALE -> {
                val (scale, pivotX, pivotY) = if (appearance.shown) {
                    val pivot = from ?: card
                    Triple(
                        Motion.OPEN_SCALE + (1f - Motion.OPEN_SCALE) * value,
                        pivot.left + pivot.width / 2,
                        pivot.top + pivot.height / 2,
                    )
                } else {
                    val end = if (launching) Motion.LAUNCH_SCALE else Motion.DISMISS_SCALE
                    Triple(end + (1f - end) * value, cx, cy)
                }
                CanvasLayer.LayerMotion(value, scale = scale, pivotX = pivotX, pivotY = pivotY)
            }
            else -> CanvasLayer.LayerMotion(value, dy = (unit * appearance.slideDp(nowMs)).roundToInt())
        }
    }

    private companion object {
        /** A floating card's corners. */
        const val CORNER_DP = 28f
    }
}
