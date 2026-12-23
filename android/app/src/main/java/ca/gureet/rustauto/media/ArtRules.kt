package ca.gureet.rustauto.media

/** Where a picture address from a media app points, and so how rustauto may open it. */
enum class ArtSource {
    /** A web address: only for an app that may use the network itself. */
    WEB,

    /** Another app's content provider or resources. */
    PROVIDER,

    /** Nothing rustauto opens for a media app. */
    REFUSED,
    ;

    companion object {
        /**
         * Sorts an address by its [scheme] and [authority]. Media apps choose
         * these addresses and rustauto opens them with its own permissions,
         * so files and anything of rustauto's own ([ownPackage]) are refused.
         */
        fun of(scheme: String?, authority: String?, ownPackage: String): ArtSource = when (scheme?.lowercase()) {
            "http", "https" -> WEB
            "content", "android.resource" -> {
                // "0@authority" names a provider in one user's profile.
                val host = authority?.substringAfterLast('@')
                if (host.isNullOrEmpty() || host == ownPackage || host.startsWith("$ownPackage.")) REFUSED else PROVIDER
            }
            else -> REFUSED
        }
    }
}

/**
 * When to try again to load pictures that failed: after [FIRST_MS], then
 * twice as long each time up to [LONGEST_MS]. A picture that failed in a
 * tunnel comes back soon after it, and one that never loads costs little.
 * Not thread-safe.
 */
class ArtRetry {
    private class Failure(val times: Int, val retryAt: Long)

    private val failures = HashMap<String, Failure>()

    fun failed(key: String, nowMs: Long) {
        val times = (failures[key]?.times ?: 0) + 1
        val delay = (FIRST_MS shl (times - 1).coerceAtMost(MAX_DOUBLINGS)).coerceAtMost(LONGEST_MS)
        failures[key] = Failure(times, nowMs + delay)
    }

    fun loaded(key: String) {
        failures.remove(key)
    }

    /** Whether [key] failed and it's too early to try it again. */
    fun waiting(key: String, nowMs: Long): Boolean = failures[key]?.let { nowMs < it.retryAt } == true

    /** How long until the first of [keys] that failed may be tried again, or null if none did. */
    fun nextIn(keys: Collection<String>, nowMs: Long): Long? =
        keys.mapNotNull { failures[it]?.retryAt }.minOrNull()?.let { (it - nowMs).coerceAtLeast(0) }

    companion object {
        const val FIRST_MS = 5_000L
        const val LONGEST_MS = 120_000L
        private const val MAX_DOUBLINGS = 5
    }
}
