package ca.gureet.rustauto.phone

/**
 * Turns the address Android gives for the other party into a number to
 * show and look up in contacts.
 *
 * A SIP call's address is `sip:` (or `sips:`) and `user@host`, sometimes
 * with `;parameters`, and some apps put the same `user@host` in the call log.
 * The user part is the number, so the host and parameters come off. A
 * `tel:` address loses its scheme; a plain number passes through.
 *
 * Pure Kotlin, unit tested on the JVM. Numbers are never logged.
 */
object CallerNumber {
    private val SCHEMES = listOf("sips:", "sip:", "tel:")

    /** Stand-ins some calling apps send as the caller's name. */
    private val PLACEHOLDERS = setOf(
        "unknown",
        "unknown caller",
        "unknown caller id",
        "unknown number",
        "no caller id",
        "private",
        "private number",
        "restricted",
        "anonymous",
    )

    /** The number in [address], or null if there is none. */
    fun of(address: String?): String? {
        var s = address?.trim() ?: return null
        SCHEMES.firstOrNull { s.startsWith(it, ignoreCase = true) }?.let { s = s.substring(it.length) }
        s = s.substringBefore(';').substringBefore('@')
        s = s.replace("%2B", "+").replace("%2b", "+").trim()
        return s.takeIf { it.isNotEmpty() }
    }

    /**
     * Whether [name] is someone's name, not an address (a SIP `user@host`)
     * or a stand-in like "Unknown Caller ID", so a contact's name or the
     * number can be shown instead.
     */
    fun isRealName(name: String?): Boolean {
        val n = name?.trim().orEmpty()
        if (n.isEmpty() || '@' in n) return false
        if (SCHEMES.any { n.startsWith(it, ignoreCase = true) }) return false
        return n.lowercase() !in PLACEHOLDERS
    }

    /** [name] if it's someone's name ([isRealName]), else null. */
    fun realName(name: String?): String? = name?.trim()?.takeIf { isRealName(it) }
}
