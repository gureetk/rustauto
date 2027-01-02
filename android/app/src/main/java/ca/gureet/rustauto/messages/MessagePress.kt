package ca.gureet.rustauto.messages

/**
 * What a finger landed on, as it was at that moment: the button, and the
 * conversation or the words it stood for. A message that arrives before the
 * finger lifts can reorder the list, change the suggested replies or replace
 * the banner, and the tap must still do what the driver aimed at.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
data class MessagePress(
    val target: MessageTarget,
    /** The key of the conversation the button is about, if it's about one. */
    val key: String? = null,
    /** The reply a suggestion or a quick reply sends. */
    val words: String? = null,
) {
    companion object {
        /** A press on the banner showing the conversation [key]. */
        fun onBanner(target: MessageTarget, key: String): MessagePress = MessagePress(target, key)

        /**
         * A press on the panel showing [view]: its list's [rows], or the
         * [suggestions] and quick [replies] of its conversation.
         */
        fun onPanel(
            target: MessageTarget,
            view: MessageView?,
            rows: List<Conversation>,
            suggestions: List<String>,
            replies: List<String>,
        ): MessagePress = when (target) {
            is MessageTarget.Row -> MessagePress(target, rows.getOrNull(target.index)?.key)
            is MessageTarget.Suggestion -> MessagePress(target, view?.key, suggestions.getOrNull(target.index))
            is MessageTarget.QuickReply -> MessagePress(target, view?.key, replies.getOrNull(target.index))
            else -> MessagePress(target, view?.key)
        }
    }
}
