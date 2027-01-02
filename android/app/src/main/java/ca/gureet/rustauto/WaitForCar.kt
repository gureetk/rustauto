package ca.gureet.rustauto

/**
 * Whether to wait for the car to start again after a session ended with the
 * cable still in.
 *
 * Usually yes: a car starts over by itself, or when the driver opens Android
 * Auto on its screen. But a car that gives up on every session within
 * seconds would go round in circles, so after [MAX_SHORT] of those in a row
 * rustauto stops, and it's up to the driver.
 *
 * Pure Kotlin, unit tested on the JVM. Main thread only.
 */
class WaitForCar {
    private var shortInARow = 0

    /** A session ended by itself, [ranMs] after the car started it. True to wait for the next one. */
    fun onEnded(ranMs: Long): Boolean {
        shortInARow = if (ranMs < SHORT_MS) shortInARow + 1 else 0
        return shortInARow < MAX_SHORT
    }

    /** The driver asked for a new session, or plugged the phone in again. */
    fun reset() {
        shortInARow = 0
    }

    companion object {
        const val SHORT_MS = 10_000L
        const val MAX_SHORT = 3
    }
}
