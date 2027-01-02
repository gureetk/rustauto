package ca.gureet.rustauto.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessagePressTest {
    private fun conversation(key: String, timeMs: Long) = Conversation(
        key = key,
        packageName = "app",
        appLabel = "App",
        title = key,
        group = false,
        messages = listOf(ChatMessage(key, "hi", timeMs)),
        canMarkRead = true,
    )

    private fun onRow(index: Int, rows: List<Conversation>) =
        MessagePress.onPanel(MessageTarget.Row(index), MessageView.Inbox(), rows, emptyList(), emptyList())

    @Test
    fun aRowKeepsItsConversationWhenANewMessageMovesIt() {
        val inbox = MessageInbox()
        inbox.seed(listOf(conversation("maya", 2), conversation("jordan", 1)))
        val press = onRow(0, inbox.unread)
        inbox.update(conversation("jordan", 3))
        assertEquals("jordan", inbox.unread[0].key)
        assertEquals("maya", press.key)
    }

    @Test
    fun aReplyKeepsItsWordsAndConversation() {
        val view = MessageView.Replies("maya")
        val suggested = MessagePress.onPanel(MessageTarget.Suggestion(1), view, emptyList(), listOf("Yes", "No"), listOf("On my way", "Later"))
        assertEquals(MessagePress(MessageTarget.Suggestion(1), "maya", "No"), suggested)
        val quick = MessagePress.onPanel(MessageTarget.QuickReply(0), view, emptyList(), listOf("Yes", "No"), listOf("On my way", "Later"))
        assertEquals(MessagePress(MessageTarget.QuickReply(0), "maya", "On my way"), quick)
    }

    @Test
    fun aButtonBelongsToTheConversationOnScreen() {
        assertEquals("maya", MessagePress.onBanner(MessageTarget.BannerReply, "maya").key)
        val back = MessagePress.onPanel(MessageTarget.Back, MessageView.Thread("maya"), emptyList(), emptyList(), emptyList())
        assertEquals("maya", back.key)
        assertNull(back.words)
    }

    @Test
    fun aRowThatIsNotThereStandsForNothing() {
        assertNull(onRow(3, listOf(conversation("maya", 1))).key)
    }
}
