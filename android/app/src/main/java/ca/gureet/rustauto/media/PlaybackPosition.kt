package ca.gureet.rustauto.media

import kotlin.math.roundToLong

/**
 * Where a track is, as a media session reports it: [positionMs] at
 * [updatedAtMs] (on the `SystemClock.elapsedRealtime()` clock), moving at
 * [speed] while [playing]. [durationMs] is 0 when the app doesn't say.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
data class PlaybackPosition(
    val positionMs: Long,
    val updatedAtMs: Long,
    val speed: Float,
    val playing: Boolean,
    val durationMs: Long,
) {
    /** The position at [nowMs], kept within the track. */
    fun at(nowMs: Long): Long {
        val moved = if (playing) ((nowMs - updatedAtMs).coerceAtLeast(0) * speed).roundToLong() else 0L
        val position = (positionMs + moved).coerceAtLeast(0)
        return if (durationMs > 0) position.coerceAtMost(durationMs) else position
    }

    /** How far through the track at [nowMs], 0 to 1; 0 with no duration. */
    fun fraction(nowMs: Long): Float =
        if (durationMs <= 0) 0f else (at(nowMs).toFloat() / durationMs).coerceIn(0f, 1f)

    companion object {
        /** `1:42`, or `1:02:03` past an hour. */
        fun format(ms: Long): String {
            val total = (ms.coerceAtLeast(0) / 1000)
            val hours = total / 3600
            val minutes = (total % 3600) / 60
            val seconds = total % 60
            return if (hours > 0) {
                "%d:%02d:%02d".format(hours, minutes, seconds)
            } else {
                "%d:%02d".format(minutes, seconds)
            }
        }
    }
}
