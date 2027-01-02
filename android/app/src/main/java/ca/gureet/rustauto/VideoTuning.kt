package ca.gureet.rustauto

/**
 * The most frames a second rustauto sends: a debugging setting for a car
 * whose picture falls behind.
 */
enum class FrameRateLimit(val fps: Int) {
    /** A little under what head units ask for, so one that falls behind has time to catch up. */
    FPS_24(24),
    FPS_30(30),

    /** Only for a head unit that asks for 60. */
    FPS_60(60),
}

/**
 * How much of the video to leave out. The user can change both on the phone
 * while it streams ([ca.gureet.rustauto.carhost.HostSettings.videoTuning]).
 */
data class VideoTuning(
    val limit: FrameRateLimit = FrameRateLimit.FPS_24,
    /** Leave out frames that would look like the one before ([FrameSchedule]). */
    val skipUnchanged: Boolean = true,
) {
    /** Frames a second for a head unit that asked for [carFps]: the limit, but never more than it asked for. */
    fun fps(carFps: Int): Int = minOf(limit.fps, carFps.coerceAtLeast(1))

    /** For the log: the settings, and what they come to for a head unit that asked for [carFps]. */
    fun describe(carFps: Int): String {
        val unchanged = if (skipUnchanged) "skipped" else "sent again"
        return "up to ${fps(carFps)} fps (limit ${limit.fps}, the car asks for $carFps), unchanged pictures $unchanged"
    }
}
