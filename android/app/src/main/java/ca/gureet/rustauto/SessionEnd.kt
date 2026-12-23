package ca.gureet.rustauto

/** How a session ended, from Rust's `SessionEnd`, which has the same numbers. */
enum class SessionEnd(val code: Int) {
    /** Something went wrong. */
    FAILED(0),

    /** The phone ended it, whether or not the car answered the goodbye. */
    PHONE_STOPPED(1),

    /** The car said goodbye. */
    CAR_STOPPED(2),

    /** The cable came out, or the car was switched off. */
    DISCONNECTED(3),

    /** The car started over on the same connection. */
    STARTED_OVER(4),
    ;

    /** Whether to show it as the last error. The others are normal ways for a drive to end. */
    val isError: Boolean get() = this == FAILED

    companion object {
        fun fromCode(code: Int): SessionEnd = entries.firstOrNull { it.code == code } ?: FAILED
    }
}
