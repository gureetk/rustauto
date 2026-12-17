package ca.gureet.rustauto.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageInboxTest {
    private fun conversation(key: String, vararg times: Long, replyAt: Long? = null): Conversation {
        val messages = times.map { ChatMessage("Maya Chen", "Message at $it", it) }.toMutableList()
        if (replyAt != null) messages += ChatMessage(null, "Reply", replyAt)
        return Conversation(key, "org.thoughtcrime.securesms", "Signal", key, false, messages.sortedBy { it.timeMs }, true)
    }

    @Test
    fun seededConversationsAreListedButNotAnnounced() {
        val inbox = MessageInbox()
        inbox.seed(listOf(conversation("a", 100), conversation("b", 200)))
        assertEquals(listOf("b", "a"), inbox.unread.map { it.key })
        // The same notification posted again isn't new.
        assertFalse(inbox.update(conversation("a", 100)))
        // A newer message is.
        assertTrue(inbox.update(conversation("a", 100, 300)))
        assertEquals(listOf("a", "b"), inbox.unread.map { it.key })
    }

    @Test
    fun aRepostWithTheOwnersReplyIsNotNewAndNotUnread() {
        val inbox = MessageInbox()
        assertTrue(inbox.update(conversation("a", 100)))
        assertFalse(inbox.update(conversation("a", 100, replyAt = 150)))
        assertTrue(inbox.unread.isEmpty())
    }

    @Test
    fun markReadHidesUntilANewerMessage() {
        val inbox = MessageInbox()
        inbox.update(conversation("a", 100))
        inbox.markRead("a")
        assertTrue(inbox.unread.isEmpty())
        // The app reposts without anything new: still read, no banner.
        assertFalse(inbox.update(conversation("a", 100)))
        assertTrue(inbox.unread.isEmpty())
        assertTrue(inbox.update(conversation("a", 100, 200)))
        assertEquals(listOf("a"), inbox.unread.map { it.key })
    }

    @Test
    fun removedConversationsLeaveTheList() {
        val inbox = MessageInbox()
        inbox.update(conversation("a", 100))
        inbox.remove("a")
        assertTrue(inbox.unread.isEmpty())
        assertNull(inbox["a"])
        inbox.update(conversation("b", 100))
        inbox.clear()
        assertTrue(inbox.unread.isEmpty())
    }
}
