package ca.gureet.rustauto.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationTest {
    private fun conversation(
        vararg messages: ChatMessage,
        group: Boolean = false,
        title: String = "Maya Chen",
    ) = Conversation(
        key = "0|org.thoughtcrime.securesms|1|null|10001",
        packageName = "org.thoughtcrime.securesms",
        appLabel = "Signal",
        title = title,
        group = group,
        messages = messages.toList(),
        canMarkRead = true,
    )

    @Test
    fun unreadIsEverythingAfterTheOwnersLastMessage() {
        val c = conversation(
            ChatMessage("Maya Chen", "Are you coming?", 1_000),
            ChatMessage(null, "Yes", 2_000),
            ChatMessage("Maya Chen", "Great", 3_000),
            ChatMessage("Maya Chen", "We're at the place", 4_000),
        )
        assertEquals(listOf("Great", "We're at the place"), c.unread.map { it.text })
        assertEquals(4_000L, c.newestUnreadMs)
        assertEquals("We're at the place", c.preview)
    }

    @Test
    fun nothingUnreadAfterTheOwnerReplies() {
        val c = conversation(
            ChatMessage("Maya Chen", "Are you coming?", 1_000),
            ChatMessage(null, "On my way", 2_000),
        )
        assertTrue(c.unread.isEmpty())
        assertNull(c.newestUnreadMs)
        assertEquals("", c.preview)
    }

    @Test
    fun groupPreviewNamesTheSender() {
        val c = conversation(ChatMessage("Jordan", "Who's driving?", 1_000), group = true, title = "Climbing crew")
        assertEquals("Jordan: Who's driving?", c.preview)
    }

    @Test
    fun spokenTextForOneToOne() {
        val c = conversation(
            ChatMessage("Maya Chen", "Are you still coming", 1_000),
            ChatMessage("Maya Chen", "We're at the place!", 2_000),
        )
        assertEquals("Maya Chen says: Are you still coming. We're at the place!", SpokenText.build(c))
    }

    @Test
    fun spokenTextForAGroupNamesEachSenderOnce() {
        val c = conversation(
            ChatMessage("Jordan", "Who's driving?", 1_000),
            ChatMessage("Jordan", "I can take three", 2_000),
            ChatMessage("Sam", "Me please", 3_000),
            group = true,
            title = "Climbing crew",
        )
        assertEquals(
            "In Climbing crew, Jordan says: Who's driving? I can take three. Sam says: Me please.",
            SpokenText.build(c),
        )
    }

    @Test
    fun spokenTextKeepsTheNewestMessages() {
        val many = (1..15).map { ChatMessage("Maya Chen", "Message $it", it.toLong()) }.toTypedArray()
        val spoken = SpokenText.build(conversation(*many))
        assertTrue(spoken.startsWith("Maya Chen says: Message 6."))
        assertTrue(spoken.endsWith("Message 15."))
    }

    @Test
    fun spokenTextIsEmptyWithNothingUnread() {
        assertEquals("", SpokenText.build(conversation(ChatMessage(null, "Hi", 1))))
    }
}
