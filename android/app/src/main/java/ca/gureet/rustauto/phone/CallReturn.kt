package ca.gureet.rustauto.phone

/**
 * When to ask the car to show rustauto again after a phone call.
 *
 * Calls go through the car's Bluetooth, so a car may switch to its own
 * screen to show who's calling, or when a call ends. Most go back to rustauto
 * by themselves; one that doesn't leaves the driver without the map. So if
 * the car's screen came up together with a call, rustauto asks for its place
 * back once the call is over: [SETTLE_MS] after it ended, and again after
 * each of [WAITS_MS] while the car keeps its screen. A screen the driver
 * chose (the Car screen tile, or the car's own buttons at any other time)
 * and one the car says is only for a moment are left alone.
 *
 * Pure Kotlin, unit tested on the JVM: it does nothing by itself. The service
 * reports what happens, with the time (`SystemClock.uptimeMillis()`), and
 * calls [step] at [nextAt]. Main thread only.
 */
class CallReturn(
    /** The call on when the session starts, if any. */
    private var call: CallState? = null,
) {
    enum class Step {
        /** Ask the car to show rustauto. */
        ASK,

        /** The car kept its screen each time; nothing more happens until the next call. */
        GIVE_UP,
    }

    /** When the call last rang, was answered or ended. */
    private var callChangedAt: Long? = null

    /** Since when the car has shown its own screen; null while it shows rustauto. */
    private var shownAt: Long? = null

    /** The car's screen came up because of a call. */
    private var forCall = false

    /** The car's screen is there because the driver asked for it, or only for a moment. */
    private var leaveIt = false

    /** When the driver asked rustauto for the car's screen, until it comes up. */
    private var exitAt: Long? = null

    private var asked = 0

    /** When to call [step] next; null while there's nothing to do. */
    var nextAt: Long? = null
        private set

    /** The phone's call is now [state], null without one. */
    fun onCall(state: CallState?, now: Long) {
        if (state == call) return
        call = state
        callChangedAt = now
        val shown = shownAt ?: return
        // The car hears of a call over Bluetooth, perhaps before Android tells rustauto.
        if (!leaveIt && now - shown <= BEFORE_CALL_MS) forCall = true
        plan(now)
    }

    /** The car switched to its own screen, [transient] if it says that's only for a moment. */
    fun onCarScreen(transient: Boolean, now: Long) {
        shownAt = now
        leaveIt = transient || within(exitAt, EXIT_MS, now)
        exitAt = null
        forCall = !leaveIt && within(callChangedAt, AFTER_CALL_MS, now)
        plan(now)
    }

    /** The driver tapped the Car screen tile: the car's screen comes up because of that, not a call. */
    fun onExit(now: Long) {
        exitAt = now
    }

    /** The car shows rustauto again. */
    fun onVideoStarted() {
        shownAt = null
        forCall = false
        leaveIt = false
        exitAt = null
        nextAt = null
    }

    /** What to do at [now]; null before [nextAt]. */
    fun step(now: Long): Step? {
        val due = nextAt ?: return null
        if (now < due) return null
        val wait = WAITS_MS.getOrNull(asked)
        if (wait == null) {
            forCall = false
            nextAt = null
            return Step.GIVE_UP
        }
        asked++
        nextAt = now + wait
        return Step.ASK
    }

    /** Starts asking once the call is over, or holds off while one is on. */
    private fun plan(now: Long) {
        asked = 0
        val shown = shownAt
        nextAt = if (!forCall || call != null || shown == null) {
            null
        } else {
            maxOf((callChangedAt ?: now) + SETTLE_MS, shown + MIN_SHOWN_MS)
        }
    }

    private fun within(since: Long?, ms: Long, now: Long): Boolean = since != null && now - since <= ms

    companion object {
        /** The car's screen coming up this soon after a call rang, was answered or ended is because of it. */
        const val AFTER_CALL_MS = 5_000L

        /** And so is one that came up this shortly before rustauto heard of the call. */
        const val BEFORE_CALL_MS = 2_000L

        /** How long the car gets to come back by itself once the call is over. */
        const val SETTLE_MS = 2_000L

        /** And after its screen came up, if that was later. */
        const val MIN_SHOWN_MS = 1_000L

        /** How long the car gets to answer each request. */
        val WAITS_MS = listOf(3_000L, 5_000L, 5_000L)

        /** How long after the Car screen tile the car's screen still counts as its doing. */
        const val EXIT_MS = 5_000L
    }
}
