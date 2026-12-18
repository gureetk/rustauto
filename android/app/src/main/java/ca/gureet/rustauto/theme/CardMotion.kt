package ca.gureet.rustauto.theme

import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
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
 * With the phone's animations off, both only fade, over [Motion.REDUCED_MS].
 * [openFrom] and [leaveForApp] are for the main thread, before it shows or
 * hides the card; everything else is for the GL thread.
 */
class CardMotion(private val style: Style) {
    enum class Style { SLIDE, SCALE }

    private val nextOrigin = AtomicReference<PixelRect?>(null)

    @Volatile
    private var nextLaunch = false

    private val appearance = Appearance()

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
            origin = nextOrigin.getAndSet(null)
            nextLaunch = false
            launching = false
            val zooming = style == Style.SLIDE && origin != null
            appearance.show(nowMs, if (zooming) Motion.ZOOM_MS else Motion.ENTER_MS)
        } else {
            launching = nextLaunch
            nextLaunch = false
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
        if (!appearance.running(nowMs) || card == null || Motion.reduced) return CanvasLayer.LayerMotion(value)
        val cx = card.left + card.width / 2
        val cy = card.top + card.height / 2
        val from = origin
        return when {
            style == Style.SLIDE && appearance.shown && from != null -> {
                val z = Motion.zoom(from, card, value)
                CanvasLayer.LayerMotion(value, z.dx.roundToInt(), z.dy.roundToInt(), z.scale, cx, cy)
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
}
