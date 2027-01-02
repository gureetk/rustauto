package ca.gureet.rustauto.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NameIndexTest {
    private var compared = 0

    /** Stands in for Android's comparison: the same last ten digits, with letters as on a keypad and extensions left out. */
    private fun same(a: String, b: String): Boolean {
        compared++
        return national(a) == national(b)
    }

    private fun national(number: String): String = number.substringBefore(" ext").substringBefore(',')
        .mapNotNull { c -> if (c.isLetter()) "22233344455566677778889999"[c.lowercaseChar() - 'a'] else c.takeIf { it.isDigit() } }
        .joinToString("").takeLast(10)

    private fun index(vararg contacts: Pair<String, String>) =
        NameIndex(contacts.map { (name, number) -> Contact(name, number, starred = false) }, ::same)

    @Test
    fun findsANumberHoweverItIsWritten() {
        val index = index("Ann" to "(555) 201-0001", "Bob" to "+1 555.201.0002")
        for (number in listOf("+15552010001", "15552010001", "5552010001", "555 201 0001")) {
            assertEquals(number, "Ann", index.nameFor(number))
        }
        assertEquals("Bob", index.nameFor("5552010002"))
        assertNull(index.nameFor("+15552010003"))
    }

    /** A VoIP app's caller is a SIP address; the number in it finds the contact. */
    @Test
    fun findsAVoipCaller() {
        val index = index("Ann" to "(555) 201-0001")
        val number = CallerNumber.of("sip:+15552010001@voip.example.com;transport=tls")!!
        assertTrue(index.isQuick(number))
        assertEquals("Ann", index.nameFor(number))
    }

    @Test
    fun findsContactsWhoseLastCharactersAreNotTheNumbersEnd() {
        val index = index(
            "Flowers" to "1-800-FLOWERS",
            "Office" to "555 201 0001 ext 12",
            "Voicemail" to "5552010002,,99",
            "Desk" to "1001",
        )
        assertEquals("Flowers", index.nameFor("+18003569377"))
        assertEquals("Office", index.nameFor("+15552010001"))
        assertEquals("Voicemail", index.nameFor("+15552010002"))
        assertEquals("Desk", index.nameFor("1001"))
    }

    @Test
    fun theFirstMatchingContactWins() {
        assertEquals("First", index("First" to "555 201 0001 ext 1", "Second" to "5552010001").nameFor("5552010001"))
        assertEquals("First", index("First" to "5552010001", "Second" to "555 201 0001 ext 1").nameFor("5552010001"))
    }

    @Test
    fun aSipUserNameIsComparedWithEveryContact() {
        val index = index("Ann" to "5552010001", "Shop" to "1-800-FLOWERS")
        assertFalse(index.isQuick("1800flowers"))
        assertEquals("Shop", index.nameFor("1800flowers"))
    }

    /** The point of the index: the time doesn't grow with the contact list. */
    @Test
    fun comparesOnlyContactsWithTheSameLastDigits() {
        val contacts = (0 until 2000).map { Contact("Contact $it", "(555) 201-%04d".format(it), starred = false) }
        val index = NameIndex(contacts, ::same)
        assertEquals("Contact 1999", index.nameFor("+15552011999"))
        assertNull(index.nameFor("+15552015000"))
        assertEquals(1, compared)
    }
}
