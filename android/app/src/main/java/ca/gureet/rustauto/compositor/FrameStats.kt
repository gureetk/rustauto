package ca.gureet.rustauto.compositor

/**
 * How often a producer (the car app drawing the map) posts new frames and
 * how old the newest one is when rustauto draws it, as one log line every
 * [INTERVAL_NANOS]. If the map lags or freezes while rustauto's own screens
 * and the video keep moving, this line shows it's the car app.
 *
 * Pure Kotlin, unit tested on the JVM. Draw thread only.
 */
class FrameStats(private val label: String) {
    private var windowStart = 0L
    private var lastTimestamp = 0L
    private var lastNewAt = 0L
    private var newFrames = 0
    private var ageSum = 0L
    private var ageMax = 0L
    private var aged = 0

    /**
     * Called each time the layer is updated, at [nowNanos] (`System.nanoTime`),
     * with the latched frame's [timestampNanos] (`SurfaceTexture.getTimestamp`,
     * 0 before the first frame). Returns the log line when an interval is up.
     */
    fun onDrawn(nowNanos: Long, timestampNanos: Long): String? {
        if (windowStart == 0L) windowStart = nowNanos
        if (timestampNanos != 0L && timestampNanos != lastTimestamp) {
            lastTimestamp = timestampNanos
            lastNewAt = nowNanos
            newFrames++
            val age = nowNanos - timestampNanos
            // A producer may stamp frames on another clock; skip ages that can't be real.
            if (age in 0..MAX_PLAUSIBLE_AGE_NANOS) {
                ageSum += age
                ageMax = maxOf(ageMax, age)
                aged++
            }
        }
        val span = nowNanos - windowStart
        if (span < INTERVAL_NANOS) return null
        val line = line(nowNanos, span)
        windowStart = nowNanos
        newFrames = 0
        ageSum = 0
        ageMax = 0
        aged = 0
        return line
    }

    private fun line(nowNanos: Long, span: Long): String {
        val secs = span / 1e9
        if (newFrames == 0) {
            val last = if (lastNewAt == 0L) "none yet" else "the last one came %.1f s ago".format((nowNanos - lastNewAt) / 1e9)
            return "$label: no new frames in %.1f s; %s".format(secs, last)
        }
        val frames = if (newFrames == 1) "1 new frame" else "$newFrames new frames"
        val base = "$label: $frames in %.1f s (%.1f fps)".format(secs, newFrames / secs)
        if (aged == 0) return base
        return "$base, %d ms old when drawn on average, oldest %d ms".format(ageSum / aged / 1_000_000, ageMax / 1_000_000)
    }

    companion object {
        const val INTERVAL_NANOS = 10_000_000_000L
        private const val MAX_PLAUSIBLE_AGE_NANOS = 60_000_000_000L
    }
}
