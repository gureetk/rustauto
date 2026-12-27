package ca.gureet.rustauto.phone

/** What happened when rustauto asked Android to place a call. */
enum class DialResult {
    /** Android took the call. It can still drop it without telling rustauto, which [DialWatch] looks for. */
    PLACED,

    /**
     * An emergency number. Android lets only the phone's own dialer call
     * these: it opens that dialer with the number filled in and drops
     * rustauto's call.
     */
    EMERGENCY,

    /** rustauto isn't allowed to make calls. */
    NOT_ALLOWED,

    /** Android refused the call. */
    FAILED,
}

/** A message in the phone screen's place about a call that isn't happening, until the driver taps OK. */
data class DialNotice(val title: String, val detail: String)

/**
 * Follows a call from the driver's tap until it starts, so one that Android
 * drops doesn't just disappear from the car screen.
 *
 * Android never says that it dropped a call; rustauto can only notice that
 * none started. So [placed] waits for one only if rustauto can see the
 * phone's calls, or the warning would follow every good call.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
class DialWatch {
    /** The number dialed and when, while waiting for its call to start. */
    private var waiting: Pair<String, Long>? = null

    var notice: DialNotice? = null
        private set

    /** Android's answer to dialing [number]. True if [check] should be called after [WAIT_MS]. */
    fun placed(number: String, result: DialResult, canSeeCalls: Boolean, nowMs: Long): Boolean {
        waiting = null
        notice = when (result) {
            DialResult.PLACED -> null
            DialResult.EMERGENCY -> DialNotice(
                "Call $number from your phone",
                "Android doesn't let rustauto make emergency calls. Press call on your phone, or use the car's own phone screen.",
            )
            DialResult.NOT_ALLOWED -> DialNotice(
                "rustauto can't make calls",
                "Allow Phone in the rustauto app, under Phone calls, or call from your phone.",
            )
            DialResult.FAILED -> NOT_STARTED
        }
        if (result == DialResult.PLACED && canSeeCalls) waiting = number to nowMs
        return waiting != null
    }

    /** A call is on the phone: whatever was dialed isn't lost, and the call takes the screen. */
    fun onCall() {
        waiting = null
        notice = null
    }

    /** The number whose call should have started by [nowMs] and didn't; [notice] then says so. Null otherwise. */
    fun check(nowMs: Long): String? {
        val (number, since) = waiting ?: return null
        if (nowMs - since < WAIT_MS) return null
        waiting = null
        notice = NOT_STARTED
        return number
    }

    fun dismiss() {
        notice = null
    }

    companion object {
        /** A call normally shows up within a second or two of dialing. */
        const val WAIT_MS = 5_000L

        private val NOT_STARTED = DialNotice("The call hasn't started", "Check your phone, or use the car's own phone screen.")
    }
}
