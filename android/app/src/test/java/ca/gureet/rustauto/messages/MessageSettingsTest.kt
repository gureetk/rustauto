package ca.gureet.rustauto.messages

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageSettingsTest {
    @Test
    fun quickRepliesRoundTrip() {
        val replies = listOf("On my way", "Driving, I'll reply when I can")
        assertEquals(replies, MessageSettings.decode(MessageSettings.encode(replies)))
    }

    @Test
    fun repliesLoseLineBreaksBlanksAndExtras() {
        val saved = MessageSettings.encode(listOf(" Hi\nthere ", "", "  ", "1", "2", "3", "4", "5", "6"))
        assertEquals(listOf("Hi there", "1", "2", "3", "4", "5"), MessageSettings.decode(saved))
    }
}
