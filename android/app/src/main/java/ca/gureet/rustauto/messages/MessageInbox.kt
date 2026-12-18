package ca.gureet.rustauto.messages

/**
 * The conversations with unread messages during one session, and which
 * messages the driver has already been shown.
 *
 * Messaging apps post the same notification again for each new message (and
 * often after a reply, with the owner's message added), so [update] tells a
 * new message from a repost by its time. Conversations already on the phone
 * when the session starts ([seed]) are listed but don't pop up.
 *
 * Marking a conversation read here hides it at once, even before the app
 * takes its notification down (some apps never do).
 *
 * Pure Kotlin, unit tested on the JVM. Main thread only.
 */
class MessageInbox {
    private val conversations = LinkedHashMap<String, Conversation>()

    /** The newest message time already announced (or read) per conversation. */
    private val announced = HashMap<String, Long>()

    /** The newest message time marked read per conversation. */
    private val readUpTo = HashMap<String, Long>()

    /** Adds the conversations already on the phone, without announcing them. */
    fun seed(list: List<Conversation>) {
        for (c in list) {
            conversations[c.key] = c
            c.newestUnreadMs?.let { announced[c.key] = it }
        }
    }

    /**
     * Adds or replaces a conversation. Returns true when it brings a message
     * the driver hasn't been shown: the time to show a banner.
     */
    fun update(conversation: Conversation): Boolean {
        conversations[conversation.key] = conversation
        val newest = conversation.newestUnreadMs ?: return false
        val seen = announced[conversation.key]
        if (seen != null && newest <= seen) return false
        announced[conversation.key] = newest
        return true
    }

    /** The app took the notification down: read on the phone, or dismissed. */
    fun remove(key: String) {
        conversations.remove(key)
    }

    /** Hides [key]'s messages until a newer one comes. */
    fun markRead(key: String) {
        val newest = conversations[key]?.newestUnreadMs ?: return
        readUpTo[key] = newest
        announced[key] = maxOf(announced[key] ?: newest, newest)
    }

    operator fun get(key: String): Conversation? = conversations[key]

    /** Conversations with unread messages, the most recent first. */
    val unread: List<Conversation>
        get() = conversations.values.filter { isUnread(it) }.sortedByDescending { it.newestUnreadMs }

    /** Whether [key] has messages the driver hasn't read. */
    fun isUnread(key: String): Boolean = conversations[key]?.let { isUnread(it) } == true

    private fun isUnread(c: Conversation): Boolean =
        c.newestUnreadMs?.let { it > (readUpTo[c.key] ?: Long.MIN_VALUE) } == true

    /**
     * [packageName]'s conversations still on the phone, as its launcher tile
     * lists them: the unread ones first, most recent first, then the rest by
     * their newest message.
     */
    fun from(packageName: String): List<Conversation> {
        val mine = conversations.values.filter { it.packageName == packageName }
        val (unread, read) = mine.partition { isUnread(it) }
        return unread.sortedByDescending { it.newestUnreadMs } +
            read.sortedByDescending { c -> c.messages.maxOfOrNull { it.timeMs } ?: Long.MIN_VALUE }
    }

    /** How many unread conversations each app has, for the launcher's badges. */
    val unreadByApp: Map<String, Int>
        get() = conversations.values.filter { isUnread(it) }.groupingBy { it.packageName }.eachCount()

    /** The conversation with the newest message, read or not. */
    val latest: Conversation?
        get() = conversations.values.maxByOrNull { c -> c.messages.maxOfOrNull { it.timeMs } ?: Long.MIN_VALUE }

    /** Drops everything, as at the end of a session. */
    fun clear() {
        conversations.clear()
        announced.clear()
        readUpTo.clear()
    }
}
