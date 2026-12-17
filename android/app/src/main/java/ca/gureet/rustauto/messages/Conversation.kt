package ca.gureet.rustauto.messages

/** One message in a conversation, as the messaging app's notification has it. */
data class ChatMessage(
    /** Who sent it; null for the phone's owner. */
    val sender: String?,
    val text: String,
    /** When it was sent, as the app reports it (milliseconds since the epoch). */
    val timeMs: Long,
) {
    val fromMe: Boolean get() = sender == null
}

/**
 * A conversation from a messaging app's `MessagingStyle` notification, as
 * Android Auto reads one: the app, the conversation's title, and its latest
 * messages (see [MessagingReader]).
 *
 * Pure Kotlin, unit tested on the JVM. The app's reply and mark-as-read
 * actions and the pictures stay with the reader, keyed by [key].
 */
data class Conversation(
    /** The notification's key, unique on the phone. */
    val key: String,
    val packageName: String,
    /** The app's name, such as "Signal". */
    val appLabel: String,
    /** The group's name, or the other person's for a one-to-one chat. */
    val title: String,
    val group: Boolean,
    /** The messages the notification holds, oldest first. */
    val messages: List<ChatMessage>,
    /** Whether the app's mark-as-read action is there. */
    val canMarkRead: Boolean,
    /**
     * Whether the app's reply action is there. Apps leave it out when they
     * hide what the message says (Signal and Molly while locked, with
     * notifications set to hide messages, or for a message request); the
     * conversation still shows and can be read aloud.
     */
    val canReply: Boolean = true,
    /** Replies the phone or the app suggests (Android's smart replies, the reply's choices). */
    val suggestions: List<String> = emptyList(),
) {
    /** The messages since the owner last wrote: the ones to show and read out. */
    val unread: List<ChatMessage>
        get() {
            val lastMine = messages.indexOfLast { it.fromMe }
            return messages.drop(lastMine + 1)
        }

    /** When the newest unread message came, or null when the owner wrote last. */
    val newestUnreadMs: Long? get() = unread.maxOfOrNull { it.timeMs }

    /** The latest unread message's first words, for the banner and the list. */
    val preview: String
        get() {
            val last = unread.lastOrNull() ?: return ""
            return if (group && last.sender != null) "${last.sender}: ${last.text}" else last.text
        }
}

/** What rustauto says aloud for a conversation, as Android Auto would. */
object SpokenText {
    /** At most this many messages are read, the newest ones. */
    const val MAX_MESSAGES = 10

    /**
     * "Maya Chen says: Are you still coming? We're at the place." for a
     * one-to-one chat; "In Climbing crew, Jordan says: … Sam says: …" for a
     * group. A sender's messages in a row are read together.
     */
    fun build(conversation: Conversation): String {
        val messages = conversation.unread.takeLast(MAX_MESSAGES)
        if (messages.isEmpty()) return ""
        val parts = mutableListOf<String>()
        if (conversation.group) parts += "In ${conversation.title},"
        var lastSender: String? = null
        for (message in messages) {
            val sender = message.sender ?: conversation.title
            if (sender != lastSender || parts.isEmpty()) {
                parts += "$sender says:"
                lastSender = sender
            }
            parts += sentence(message.text)
        }
        return parts.joinToString(" ")
    }

    /** Ends [text] with a full stop if it has no closing punctuation, so the voice pauses between messages. */
    private fun sentence(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return trimmed
        return if (trimmed.last() in ".!?…") trimmed else "$trimmed."
    }
}
