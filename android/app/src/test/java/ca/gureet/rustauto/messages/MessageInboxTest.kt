package ca.gureet.rustauto.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageInboxTest {
    private fun conversation(
        key: String,
        vararg times: Long,
        replyAt: Long? = null,
        app: String = "org.thoughtcrime.securesms",
    ): Conversation {
        val messages = times.map { ChatMessage("Maya Chen", "Message at $it", it) }.toMutableList()
        if (replyAt != null) messages += ChatMessage(null, "Reply", replyAt)
        return Conversation(key, app, "Signal", key, false, messages.sortedBy { it.timeMs }, true)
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

    @Test
    fun anAppsListHasItsUnreadConversationsFirstThenTheRest() {
        val inbox = MessageInbox()
        inbox.update(conversation("old", 100, app = MOLLY))
        inbox.update(conversation("answered", 300, replyAt = 400, app = MOLLY))
        inbox.update(conversation("new", 200, app = MOLLY))
        inbox.update(conversation("read", 500, app = MOLLY))
        inbox.update(conversation("signal", 600))
        inbox.markRead("read")
        // Unread, newest first, then the read and answered ones by their newest message.
        assertEquals(listOf("new", "old", "read", "answered"), inbox.from(MOLLY).map { it.key })
        assertTrue(inbox.isUnread("new"))
        assertFalse(inbox.isUnread("read"))
        assertFalse(inbox.isUnread("answered"))
        assertFalse(inbox.isUnread("gone"))
        assertTrue(inbox.from("com.whatsapp").isEmpty())
    }

    @Test
    fun unreadIsCountedPerApp() {
        val inbox = MessageInbox()
        inbox.update(conversation("a", 100, app = MOLLY))
        inbox.update(conversation("b", 200, app = MOLLY))
        inbox.update(conversation("c", 300))
        inbox.update(conversation("d", 400, app = WHATSAPP))
        inbox.markRead("d")
        assertEquals(mapOf(MOLLY to 2, "org.thoughtcrime.securesms" to 1), inbox.unreadByApp)
    }

    private companion object {
        const val MOLLY = "im.molly.app"
        const val WHATSAPP = "com.whatsapp"
    }
}
