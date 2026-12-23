package ca.gureet.rustauto.phone

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateUtils
import android.util.Log
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.dashboard.TouchMapping
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.DragScroll
import kotlin.math.roundToInt

/**
 * The phone on the car screen: recents, contacts and a keypad to place
 * calls, and the call itself (answer, decline, hang up, mute, touch tones).
 * Drawn in the same place as the media screen, which it replaces while open.
 *
 * It opens by itself when a call rings or starts, and goes back to whatever
 * was showing when the call ends, unless the driver opened it. A call that
 * can't be made from here, or that never starts, gets a message instead of
 * disappearing ([DialWatch]). Recents and
 * contacts scroll and fling under one finger ([DragScroll]).
 *
 * Main thread only. Never logs names or numbers.
 */
class PhoneScreen(
    private val context: Context,
    private val painter: PhonePainter,
    /** The screen opened or closed by itself (a call started, ended or never came); the scene shows or hides its layer. */
    private val onOpenChanged: (Boolean) -> Unit,
    /** A call started, changed or ended, open or not: the rail's call chip follows it. */
    private val onCallChanged: () -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private val book = PhoneBook(context) { relayout() }
    private val watcher = CallStateWatcher(context)
    private val callListener: () -> Unit = { onCall() }

    private var area: PixelRect? = null
    private var unit = 1f
    private var tab = PhoneTab.RECENTS
    private val scroller = DragScroll()
    private var typed = ""
    private var callKeypad = false
    private var call: CallInfo? = null
    /** Opened for a call rather than by the driver: closes again when the call ends, or its notice is dismissed. */
    private var openedForCall = false
    private val dialWatch = DialWatch()
    /** The last call was dialed from the keypad: its number goes back there if the call doesn't start. */
    private var dialedFromKeypad = false

    private val dialCheck = Runnable {
        val number = dialWatch.check(SystemClock.elapsedRealtime()) ?: return@Runnable
        Log.w("rustauto", "phone: no call started after dialing")
        if (dialedFromKeypad && typed.isEmpty()) typed = number
        if (!isOpen) {
            // The driver went back to the map thinking the call was on its way.
            isOpen = true
            openedForCall = true
            onOpenChanged(true)
        }
        relayout()
    }

    private var pressed: PhoneTarget? = null

    /** Moves a fling on by a frame, until it stops. */
    private val flingStep = object : Runnable {
        override fun run() {
            val l = layout ?: return
            if (!isOpen) return
            val moving = scroller.step(SystemClock.uptimeMillis(), l.maxScroll)
            relayout()
            if (moving) main.postDelayed(this, DragScroll.FRAME_MS)
        }
    }

    var theme: CarTheme = CarTheme.NIGHT
    var layout: PhoneLayout? = null
        private set
    var isOpen = false
        private set

    /** A call is ringing or in progress. */
    val inCall: Boolean get() = call != null

    /**
     * What the rail's clock shows during a call while this screen is closed:
     * the call's time, or empty while it rings, dials or is on hold, or when
     * its answer time isn't known. Null without a call, or while the screen
     * shows it.
     */
    val railChip: String?
        get() {
            val c = call ?: return null
            if (isOpen) return null
            val connected = c.connectedAt?.takeIf { c.state == CallState.ACTIVE } ?: return ""
            return DateUtils.formatElapsedTime((SystemClock.elapsedRealtime() - connected) / 1000)
        }

    fun start() {
        CallCenter.addListener(callListener)
        watcher.start()
        onCall()
    }

    fun stop() {
        CallCenter.removeListener(callListener)
        watcher.stop()
        book.stop()
        main.removeCallbacks(flingStep)
        main.removeCallbacks(dialCheck)
        painter.show(null)
    }

    /** Opens the phone screen, growing out of [from] (the launcher's phone tile) if given. */
    fun open(from: PixelRect? = null) {
        if (isOpen) return
        isOpen = true
        openedForCall = false
        painter.openFrom(from)
        book.refresh()
        relayout()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        dialWatch.dismiss()
        cancel()
        painter.show(null)
    }

    fun place(area: PixelRect, density: Float, scale: Float) {
        this.area = area
        unit = density * scale
        relayout()
    }

    /** Once a second: the call's timer. */
    fun tick() {
        if (isOpen && call?.connectedAt != null) render()
    }

    private fun onCall() {
        val previous = call
        call = CallCenter.current
        val now = call
        if (now != null) {
            dialWatch.onCall()
            main.removeCallbacks(dialCheck)
            // An emergency number stays on the keypad until its call is made, on the phone.
            if (dialedFromKeypad && now.state != CallState.RINGING) {
                typed = ""
                dialedFromKeypad = false
            }
        }
        if (now != null && previous == null) {
            callKeypad = false
            if (!isOpen) {
                isOpen = true
                openedForCall = true
                book.refresh()
                onOpenChanged(true)
            }
        } else if (now == null && previous != null) {
            loggedCaller = null
            book.refresh()
            if (openedForCall && isOpen) {
                close()
                onOpenChanged(false)
            }
        }
        relayout()
        onCallChanged()
    }

    /** A finger landing at ([x], [y]): the phone screen's if it's on the card. A finger landing on a moving list only stops it. */
    fun press(x: Int, y: Int, timeMs: Long): Boolean {
        val l = layout ?: return false
        if (!isOpen || !inside(l.area, x, y)) return false
        main.removeCallbacks(flingStep)
        val caught = scroller.press(y, timeMs)
        pressed = if (caught) null else l.hit(x, y)
        render()
        return true
    }

    fun onTouch(action: Int, x: Int, y: Int, timeMs: Long) {
        val l = layout ?: return
        when (action) {
            TouchMapping.ACTION_DRAG -> {
                // Only the list scrolls; elsewhere a finger sliding off a button lets it go.
                val max = if (l.list != null) l.maxScroll else 0
                if (scroller.drag(y, timeMs, max, l.px(DragScroll.SLOP_DP).roundToInt())) {
                    pressed = null
                    relayout()
                } else if (pressed != null && l.hit(x, y) != pressed) {
                    pressed = null
                    render()
                }
            }
            TouchMapping.ACTION_RELEASE -> {
                val target = pressed
                pressed = null
                val scrolled = scroller.release(timeMs, l.maxScroll, l.unit)
                if (!scrolled && target != null && l.hit(x, y) == target) tap(target) else render()
                if (scroller.flinging) main.postDelayed(flingStep, DragScroll.FRAME_MS)
            }
        }
    }

    fun cancel() {
        pressed = null
        scroller.cancel()
        main.removeCallbacks(flingStep)
    }

    private fun tap(target: PhoneTarget) {
        when (target) {
            is PhoneTarget.Tab -> {
                if (target.tab != tab) scroller.reset()
                tab = target.tab
                if (tab != PhoneTab.KEYPAD) book.refresh()
            }
            is PhoneTarget.Row -> rowNumber(target.index)?.let { dial(it, fromKeypad = false) }
            is PhoneTarget.Digit -> if (call != null) {
                CallCenter.tone(target.char)
            } else if (typed.length < MAX_TYPED) {
                typed += target.char
            }
            PhoneTarget.Backspace -> typed = typed.dropLast(1)
            PhoneTarget.Dial -> if (typed.isNotBlank()) dial(typed, fromKeypad = true)
            PhoneTarget.Answer -> CallCenter.answer(context)
            PhoneTarget.Decline, PhoneTarget.HangUp -> CallCenter.hangUp(context)
            PhoneTarget.Mute -> call?.let { CallCenter.setMuted(!it.muted) }
            PhoneTarget.CallKeypad -> callKeypad = !callKeypad
            PhoneTarget.DismissNotice -> {
                dialWatch.dismiss()
                if (openedForCall) {
                    close()
                    onOpenChanged(false)
                }
            }
        }
        relayout()
    }

    /** Calls [number], and shows a notice if that can't work or no call has started after [DialWatch.WAIT_MS]. */
    private fun dial(number: String, fromKeypad: Boolean) {
        val result = CallCenter.call(context, number)
        dialedFromKeypad = fromKeypad
        main.removeCallbacks(dialCheck)
        if (dialWatch.placed(number, result, canSeeCalls = watcher.listening, SystemClock.elapsedRealtime())) {
            main.postDelayed(dialCheck, DialWatch.WAIT_MS)
        }
        // A number that wasn't called stays on the keypad.
        if (fromKeypad && result == DialResult.PLACED) typed = ""
    }

    private fun rowNumber(index: Int): String? = when (tab) {
        PhoneTab.RECENTS -> book.recents.getOrNull(index)?.number
        PhoneTab.CONTACTS -> book.contacts.getOrNull(index)?.number
        PhoneTab.KEYPAD -> null
    }

    private fun view(): PhoneView {
        val c = call ?: return if (dialWatch.notice != null) PhoneView.Notice else PhoneView.Browse(tab)
        return PhoneView.InCall(ringing = c.state == CallState.RINGING, fullControl = c.fullControl, keypad = callKeypad)
    }

    private fun relayout() {
        val a = area
        if (!isOpen || a == null) return
        val rows = when (tab) {
            PhoneTab.RECENTS -> book.recents.size
            PhoneTab.CONTACTS -> book.contacts.size
            PhoneTab.KEYPAD -> 0
        }
        val next = PhoneLayout.compute(a, unit, view(), rows, scroller.offset)
        // Fewer rows (a refresh) or a smaller card: keep the scroll inside the list.
        if (next.scroll != scroller.offset) scroller.clamp(next.maxScroll)
        layout = next
        render()
    }

    fun render() {
        if (!isOpen) return
        val l = layout ?: return
        val c = call
        val frame = PhoneFrame(layout = l, theme = theme, pressed = pressed, typed = typed)
        painter.show(
            when {
                c != null -> {
                    // The phone's own contact first: a calling app's name may only be a stand-in.
                    val name = book.nameFor(c.number) ?: c.name
                    logCaller(c, name)
                    frame.copy(
                        callTitle = name ?: c.number ?: "Unknown caller",
                        callSubtitle = if (name == null && c.number == null && !c.fullControl && !book.canReadCallLog) {
                            // Without call log access Android doesn't tell rustauto who's calling.
                            "${callStatus(c, showNumber = false)} · Allow Call logs in rustauto's settings to see who's calling"
                        } else {
                            callStatus(c, showNumber = name != null)
                        },
                        callAvatar = name,
                        muted = c.muted,
                    )
                }
                dialWatch.notice != null -> frame.copy(notice = dialWatch.notice)
                tab == PhoneTab.RECENTS -> frame.copy(
                    rows = visible(l, book.recents) { r ->
                        val name = book.nameFor(r.number) ?: r.name
                        val who = name ?: r.number
                        PhoneRow(
                            title = if (r.count > 1) "$who (${r.count})" else who,
                            subtitle = "${KIND_LABELS.getValue(r.kind)} · ${relativeTime(r.timeMs)}",
                            missed = r.kind == CallKind.MISSED,
                            avatar = name,
                        )
                    },
                    empty = if (book.canReadCallLog) "No recent calls" else "Allow call log access in rustauto's car screen settings",
                )
                tab == PhoneTab.CONTACTS -> frame.copy(
                    rows = visible(l, book.contacts) { PhoneRow(if (it.starred) "★ ${it.name}" else it.name, it.number, avatar = it.name) },
                    empty = if (book.canReadContacts) "No contacts with a phone number" else "Allow contacts access in rustauto's car screen settings",
                )
                else -> frame
            },
        )
    }

    /** Words only the rows of [items] on screen: scrolling does this for every frame. */
    private fun <T> visible(l: PhoneLayout, items: List<T>, word: (T) -> PhoneRow): Map<Int, PhoneRow> =
        l.visibleRows.filter { it in items.indices }.associateWith { word(items[it]) }

    /** What was last logged about the caller, so each change is logged once. */
    private var loggedCaller: String? = null

    /**
     * Logs whether rustauto knows who's calling and why not, never the
     * number or the name: for "Unknown caller" in a shared log.
     */
    private fun logCaller(c: CallInfo, name: String?) {
        val line = "phone: caller number ${if (c.number != null) "known" else "not given"}, " +
            "name ${if (name != null) "found" else "not found"}, " +
            "via ${if (c.fullControl) "in-call service" else "telephony"}, " +
            "call logs ${if (book.canReadCallLog) "allowed" else "not allowed"}, " +
            "contacts ${if (book.canReadContacts) "allowed" else "not allowed"}"
        if (line == loggedCaller) return
        loggedCaller = line
        Log.i("rustauto", line)
    }

    private fun callStatus(c: CallInfo, showNumber: Boolean): String {
        val state = when (c.state) {
            CallState.RINGING -> "Incoming call"
            CallState.DIALING -> "Calling…"
            CallState.ON_HOLD -> "On hold"
            CallState.ACTIVE -> c.connectedAt?.let { DateUtils.formatElapsedTime((SystemClock.elapsedRealtime() - it) / 1000) } ?: "In call"
        }
        val muted = if (c.muted) " · Muted" else ""
        return if (showNumber && c.number != null) "${c.number} · $state$muted" else "$state$muted"
    }

    private fun relativeTime(timeMs: Long): String =
        DateUtils.getRelativeTimeSpanString(timeMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()

    private fun inside(r: PixelRect, x: Int, y: Int) = x >= r.left && x < r.right && y >= r.top && y < r.bottom

    private companion object {
        const val MAX_TYPED = 32
        val KIND_LABELS = mapOf(CallKind.INCOMING to "Incoming", CallKind.OUTGOING to "Outgoing", CallKind.MISSED to "Missed")
    }
}
