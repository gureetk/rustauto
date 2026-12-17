package ca.gureet.rustauto.messages

/**
 * A timer the painter draws smoothly: the banner's countdown line and the
 * reply's undo bar. The main thread hands over how far it had run
 * ([elapsedMs]) at [sinceMs] (`SystemClock.uptimeMillis()`), and whether
 * it's still running; the painter works out where it is at the moment it
 * paints, every video frame while it runs, instead of in steps.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
data class Countdown(
    val durationMs: Long,
    val elapsedMs: Long,
    val sinceMs: Long,
    /** False while it's paused (the banner is touched or read aloud) or over. */
    val running: Boolean,
) {
    /** How long it has run at [nowMs], at most [durationMs]. */
    fun elapsedAt(nowMs: Long): Long {
        val more = if (running) (nowMs - sinceMs).coerceAtLeast(0L) else 0L
        return (elapsedMs + more).coerceIn(0L, durationMs.coerceAtLeast(0L))
    }

    /** How much of it has run at [nowMs], 0 to 1. */
    fun progressAt(nowMs: Long): Float =
        if (durationMs <= 0L) 1f else elapsedAt(nowMs).toFloat() / durationMs

    /** How much is left at [nowMs], 1 to 0. */
    fun remainingAt(nowMs: Long): Float = 1f - progressAt(nowMs)

    /** Whole seconds left at [nowMs], rounded up, at least 1 until it's over. */
    fun secondsLeftAt(nowMs: Long): Int {
        val left = durationMs - elapsedAt(nowMs)
        return if (left <= 0L) 0 else ((left + 999L) / 1000L).toInt()
    }
}
