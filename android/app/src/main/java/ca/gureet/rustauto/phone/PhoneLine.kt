package ca.gureet.rustauto.phone

/** One call as the telephony service lets rustauto see it. */
internal data class LineCall(
    val number: String?,
    /** When it was answered, or null if that isn't known. */
    val answeredAt: Long? = null,
)

/**
 * Puts the telephony service's three states (ringing, off hook, idle)
 * together into the call to show, without mixing a second caller up with the
 * call that's already on.
 *
 * Off hook means different things: an outgoing call has started dialing, an
 * incoming one was answered, or a second caller stopped ringing during a
 * call. In that last case Android gives the second caller's number whether
 * that call was answered or not. Declining or ignoring a second call is the
 * usual case, so the first call stays unless the driver answered on the car
 * screen; one answered on the phone or with the car's own buttons isn't
 * noticed.
 *
 * Android never says when an outgoing call is answered, so it has no answer
 * time, and neither has a call that was on before rustauto started watching.
 *
 * Pure Kotlin, unit tested on the JVM. Main thread only.
 */
internal class PhoneLine {
    private var active: LineCall? = null
    private var ringing: LineCall? = null

    val isRinging: Boolean get() = ringing != null

    /** The call to show: the one ringing, else the one that's on. */
    val shown: LineCall? get() = ringing ?: active

    /** A call rings; [number] may come later, in a second report of the same ringing. */
    fun ringing(number: String?) {
        ringing = LineCall(number ?: ringing?.number)
    }

    /**
     * The line is in use, reported with [number]. [dialed] is the number just
     * dialed, if any; [answeredHere] is whether the driver answered the
     * ringing call on the car screen.
     */
    fun offHook(number: String?, dialed: String?, answeredHere: Boolean, nowMs: Long) {
        val rang = ringing
        val on = active
        ringing = null
        active = when {
            rang != null && (on == null || answeredHere) -> LineCall(rang.number ?: number, answeredAt = nowMs)
            rang != null -> on
            on != null -> on.copy(number = on.number ?: number)
            else -> LineCall(number ?: dialed)
        }
    }

    fun idle() {
        active = null
        ringing = null
    }

    /** An outgoing call's [number], announced after it went off hook. True if the call on now had none. */
    fun fillNumber(number: String): Boolean {
        val on = active ?: return false
        if (isRinging || on.number != null) return false
        active = on.copy(number = number)
        return true
    }
}
