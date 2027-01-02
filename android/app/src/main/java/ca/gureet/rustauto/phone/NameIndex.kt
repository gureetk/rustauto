package ca.gureet.rustauto.phone

/**
 * Finds the contact a number belongs to without comparing it with all of
 * them. [same] decides whether two numbers match ([sameNumber] in the app)
 * and is slow, about 10 µs on a fast machine, so it only runs on contacts
 * whose last digits agree.
 *
 * Two ways of writing one number differ at the front (`+1`, a trunk `0`),
 * not in the last digits. That doesn't hold for every contact: letters
 * stand for digits, an extension or pause comes after the number, and a
 * short number has little to go by. Those few are always compared.
 *
 * Pure Kotlin, unit tested on the JVM. Safe to use from any thread.
 */
internal class NameIndex(
    private val contacts: List<Contact>,
    private val same: (contact: String, number: String) -> Boolean,
) {
    /** Positions in [contacts], in order, by the number's last digits. */
    private val byEnd = HashMap<String, MutableList<Int>>()

    /** Positions of the contacts whose last digits say too little. */
    private val alwaysCompared = mutableListOf<Int>()

    init {
        contacts.forEachIndexed { i, contact ->
            val digits = plainDigits(contact.number)
            if (digits == null || digits.length < MIN_DIGITS) {
                alwaysCompared += i
            } else {
                byEnd.getOrPut(digits.takeLast(KEY_DIGITS)) { mutableListOf() } += i
            }
        }
    }

    /** Whether [nameFor] is quick for [number]. If not (a SIP user name, say), it compares every contact. */
    fun isQuick(number: String): Boolean = plainDigits(number) != null

    /** The name of the first contact with [number], or null. */
    fun nameFor(number: String): String? {
        val digits = plainDigits(number)
            ?: return contacts.firstOrNull { same(it.number, number) }?.name
        val candidates = byEnd[digits.takeLast(KEY_DIGITS)].orEmpty() + alwaysCompared
        return candidates.sorted().firstOrNull { same(contacts[it].number, number) }?.let { contacts[it].name }
    }

    private companion object {
        const val KEY_DIGITS = 4

        /** Shorter than this, a country code could be most of the number. */
        const val MIN_DIGITS = 7

        /** What people put between digits, besides spaces. */
        const val PUNCTUATION = "+-().\u2010\u2011\u2013"

        /** The digits of [number], or null if it has anything but digits, spaces and [PUNCTUATION]. */
        fun plainDigits(number: String): String? {
            val out = StringBuilder(number.length)
            for (c in number) {
                when {
                    c in '0'..'9' -> out.append(c)
                    c.isWhitespace() || c in PUNCTUATION -> Unit
                    else -> return null
                }
            }
            return out.toString().takeIf { it.isNotEmpty() }
        }
    }
}
