package ca.gureet.rustauto.template

import android.os.Handler
import android.os.Looper
import android.util.Log
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.dashboard.TouchMapping
import ca.gureet.rustauto.projection.SceneScreen
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.Frames
import ca.gureet.rustauto.theme.ListTouch

/**
 * The car app's own screen on the car screen. Keeps the screen the app's
 * template asks for ([show]), lays it out in the part of the dashboard that
 * shows the map ([place]), hands it to the [painter], and turns the
 * driver's taps into calls to the app ([perform]): button and row clicks,
 * toggles, list selection, search text from rustauto's keyboard, and back.
 * rustauto's own map buttons go to the app as gestures on its map instead
 * ([scrollMap], [zoomMap]).
 *
 * Scrolling, the keyboard and the typed text belong to one screen and start
 * over when the app shows another.
 *
 * Main thread only.
 */
class TemplateController(
    private val painter: TemplatePainter,
    private val perform: (TemplateTap) -> Unit,
    /** Moves the app's map, as a finger on it would. */
    private val scrollMap: (MapGesture.Scroll) -> Unit,
    /** Zooms the app's map about its middle: by 2 is one level in. */
    private val zoomMap: (factor: Float) -> Unit,
    /** The screen changed in a way that may move its card; the scene lays everything out again. */
    private val onScreenChanged: () -> Unit,
    /** The app's name, for the search card ("Search Vela Maps"). */
    private val appName: String? = null,
    /** Which of the app's buttons are its Search and End. */
    private val rules: ButtonRules = ButtonRules.NONE,
) : SceneScreen {
    /** Day or night colours, set by the scene before it renders. */
    override var theme: CarTheme = CarTheme.NIGHT

    private data class Placement(
        val area: PixelRect,
        val density: Float,
        val scale: Float,
        val obstacles: List<PixelRect>,
        val endInCard: Boolean,
    )

    private val main = Handler(Looper.getMainLooper())
    private val touch = ListTouch<TemplateTarget>(Frames.OnMain(), maxScroll = { layout?.maxScroll }, onScroll = { relayout() })
    private val frames = Frames.OnMain()
    private val mover = MapMover()
    private var screen: CarScreen? = null
    private var state = TemplateState()
    private var placement: Placement? = null
    private var toast: String? = null
    private var lastVisible: Pair<Int, Int>? = null
    private val hideToast = Runnable {
        toast = null
        relayout()
    }
    private val hidePad = Runnable { if (mover.moving) keepPad() else showPad(false) }

    /** Moves the map on by a frame, while an arrow is held. */
    private val moveStep = object : Runnable {
        override fun run() {
            mover.step(frames.now())?.let { scrollMap(it) }
            if (mover.moving) frames.next(this)
        }
    }

    /** Where the current screen is drawn, or null when there's none. */
    var layout: TemplateLayout? = null
        private set

    /** The part of the map the screen's card covers, for the app's visible area. */
    val covered: PixelRect? get() = layout?.covered

    /** The app's End navigation button, drawn on the trip card instead of over the map. */
    val endAction: ScreenAction?
        get() = screen?.takeIf { it.kind == ScreenKind.MAP }?.actions?.firstOrNull { rules.isEnd(it) }

    /** Taps the app's End navigation button (from the turn card). */
    fun endNavigation() {
        val s = screen ?: return
        endAction?.let { tapAction(s, it) }
    }

    /** The screen covers the whole map (a list, search or message), so nothing floats over it. */
    val coversMap: Boolean get() = screen?.kind == ScreenKind.FULL && layout?.panel != null

    /** The app sent [next] (or stopped, for null). */
    fun show(next: CarScreen?) {
        val previous = screen
        screen = next
        if (next == null || previous == null || !sameScreen(previous, next)) {
            val search = next?.search
            state = TemplateState(query = search?.initialText.orEmpty(), keyboard = search?.showKeyboard == true)
            cancelTouch()
            main.removeCallbacks(hidePad)
            touch.reset()
            lastVisible = null
        } else {
            // Once the app's own selection matches the driver's choice, the app's wins again.
            val selected = state.selected
            if (selected != null && next.list?.selected == selected) state = state.copy(selected = null)
        }
        onScreenChanged()
    }

    /**
     * Whether [next] is [previous] brought up to date. The map's template
     * gets a new id each time the app sends it, several times a minute on a
     * drive, and has nothing to start over: a finger on a button stays down,
     * and the arrows stay out.
     */
    private fun sameScreen(previous: CarScreen, next: CarScreen): Boolean =
        next.template == previous.template && (next.id == previous.id || (next.kind == ScreenKind.MAP && previous.kind == ScreenKind.MAP))

    /**
     * Lays the screen out in [area] (the dashboard's map), keeping clear of
     * rustauto's own cards in [obstacles].
     */
    fun place(area: PixelRect, density: Float, scale: Float, obstacles: List<PixelRect>, endInCard: Boolean = false) {
        val next = Placement(area, density, scale, obstacles, endInCard)
        if (next != placement) cancelTouch()
        placement = next
        mover.density = density
        relayout()
    }

    /** Shows the app's toast for two seconds, or three and a half for a long one. */
    fun toast(text: String, long: Boolean) {
        toast = text
        main.removeCallbacks(hideToast)
        main.postDelayed(hideToast, if (long) LONG_TOAST_MS else SHORT_TOAST_MS)
        relayout()
    }

    /** A finger went down at ([x], [y]) in visible-area pixels. Returns false if it's not on the screen's cards or buttons. */
    override fun press(x: Int, y: Int, timeMs: Long): Boolean {
        val current = layout ?: return false
        val target = current.hitTest(x, y) ?: return false
        touch.press(y, timeMs, target.takeIf { it != TemplateTarget.Surface }, scrolls = current.scrollsAt(x, y))
        if (target is TemplateTarget.Pan) {
            Log.i(TAG, "car screen: move the map ${target.direction.name.lowercase()}")
            mover.press(target.direction, frames.now())
            frames.cancel(moveStep)
            frames.next(moveStep)
        }
        keepPad()
        render()
        return true
    }

    /** The finger that [press] took moved ([TouchMapping.ACTION_DRAG]) or came up ([TouchMapping.ACTION_RELEASE]). */
    override fun onTouch(action: Int, x: Int, y: Int, timeMs: Long) {
        val current = layout ?: return
        when (action) {
            TouchMapping.ACTION_DRAG -> {
                if (touch.drag(y, timeMs, current.px(1f), current.hitTest(x, y))) relayout() else render()
                if (touch.pressed == null) mover.release()
            }
            TouchMapping.ACTION_RELEASE -> {
                mover.release()
                keepPad()
                val tapped = touch.release(timeMs, current.px(1f), current.hitTest(x, y))
                render()
                tapped?.let { tap(it) }
            }
        }
    }

    /** Forgets the finger (a second one landed, or the layout changed). */
    override fun cancel() {
        cancelTouch()
        render()
    }

    override fun stop() {
        cancelTouch()
        main.removeCallbacks(hideToast)
        main.removeCallbacks(hidePad)
    }

    private fun cancelTouch() {
        touch.cancel()
        frames.cancel(moveStep)
        mover.cancel()
    }

    /** Brings the arrows that move the map out, or puts them away. */
    private fun showPad(show: Boolean) {
        state = state.copy(panPad = show)
        keepPad()
        relayout()
    }

    /** The arrows go away by themselves once they haven't been touched for a while. */
    private fun keepPad() {
        main.removeCallbacks(hidePad)
        if (state.panPad) main.postDelayed(hidePad, PAD_MS)
    }

    /** Hands the painter what to draw now. */
    override fun render() {
        val s = screen
        val l = layout
        painter.show(if (s == null || l == null) null else TemplateFrame(s, l, state, touch.pressed, toast.takeIf { l.toast != null }, theme))
    }

    private fun relayout() {
        val s = screen
        val p = placement
        state = state.copy(scroll = touch.offset)
        val next = if (s == null || p == null) {
            null
        } else {
            TemplateLayout.compute(s, p.area, p.density, p.scale, p.obstacles, state, painter.measure, toast, appName, p.endInCard, rules)
        }
        layout = next
        // Something took the arrows' place.
        if (next?.panPad == null) mover.release()
        // The layout keeps the scroll inside the list.
        if (next != null) {
            touch.clamp(next.maxScroll)
            state = state.copy(scroll = next.scroll)
        }
        reportVisibleRows(s, next)
        render()
    }

    /** Tells an app that asked (`OnItemVisibilityChangedListener`) which rows are on screen. */
    private fun reportVisibleRows(s: CarScreen?, l: TemplateLayout?) {
        val handle = s?.list?.visibilityHandle ?: return
        if (handle == Handle.NONE) return
        val range = l?.visibleRange() ?: return
        if (range == lastVisible) return
        lastVisible = range
        perform(TemplateTap.Visible(handle, range.first, range.second))
    }

    private fun tap(target: TemplateTarget) {
        val s = screen ?: return
        when (target) {
            is TemplateTarget.Button -> tapAction(s, target.action)
            is TemplateTarget.Row -> tapRow(s, target.row)
            TemplateTarget.SearchBox -> {
                Log.i(TAG, "car screen tap: search box")
                state = state.copy(keyboard = true)
                relayout()
            }
            is TemplateTarget.KeyTarget -> type(s, target.key)
            // The map moved while it was held.
            is TemplateTarget.Pan, TemplateTarget.Surface -> Unit
        }
    }

    private fun tapAction(s: CarScreen, action: ScreenAction) {
        Log.i(TAG, "car screen tap: ${action.describe()}")
        if (!action.enabled) return
        when (action.kind) {
            ActionKind.BACK -> if (s.search != null && state.keyboard) {
                // Back closes the keyboard first, as on a phone.
                state = state.copy(keyboard = false)
                relayout()
            } else {
                perform(TemplateTap.Back)
            }
            ActionKind.CUSTOM -> {
                // Back to the vehicle: done looking around.
                if (state.panPad && action == layout?.mapStrip?.lastOrNull()?.action) showPad(false)
                if (action.handle != Handle.NONE) perform(TemplateTap.Click(action.handle))
            }
            ActionKind.ZOOM_IN -> zoomMap(MapGestures.DOUBLE_TAP_FACTOR)
            ActionKind.ZOOM_OUT -> zoomMap(1f / MapGestures.DOUBLE_TAP_FACTOR)
            ActionKind.MOVE -> showPad(!state.panPad)
            ActionKind.APP_ICON, ActionKind.PAN -> Unit
        }
    }

    private fun tapRow(s: CarScreen, row: ScreenRow) {
        val list = s.list ?: return
        Log.i(TAG, "car screen tap: row ${row.index}")
        val toggle = row.toggle
        when {
            list.selectable -> {
                state = state.copy(selected = row.index)
                relayout()
                if (list.selectHandle != Handle.NONE) perform(TemplateTap.Select(list.selectHandle, row.index))
            }
            toggle != null -> if (toggle.enabled) perform(TemplateTap.Toggle(toggle.handle, !toggle.checked))
            row.handle != Handle.NONE -> perform(TemplateTap.Click(row.handle))
        }
    }

    private fun type(s: CarScreen, key: Key) {
        val search = s.search ?: return
        when (key) {
            Key.Mode -> state = state.copy(numbers = !state.numbers)
            Key.Search -> {
                // The query itself stays out of the log.
                Log.i(TAG, "car screen search: submitted ${state.query.length} characters")
                state = state.copy(keyboard = false)
                perform(TemplateTap.SearchSubmitted(search.handle, state.query))
            }
            else -> {
                val next = Keyboard.type(state.query, key)
                if (next != state.query) {
                    state = state.copy(query = next)
                    touch.reset()
                    perform(TemplateTap.SearchChanged(search.handle, next))
                }
            }
        }
        relayout()
    }

    private companion object {
        const val TAG = "rustauto"
        const val SHORT_TOAST_MS = 2_000L
        const val LONG_TOAST_MS = 3_500L

        /** How long the arrows stay out after the last touch on the screen's buttons. */
        const val PAD_MS = 12_000L
    }
}
