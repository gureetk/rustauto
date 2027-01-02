package ca.gureet.rustauto.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Made-up numbers (555-01xx) and documentation addresses (192.0.2.0/24, example.com).
class CallerNumberTest {
    @Test
    fun aSipAddressGivesItsUserPart() {
        assertEquals("5550100", CallerNumber.of("5550100@192.0.2.10"))
        assertEquals("5550100", CallerNumber.of("sip:5550100@192.0.2.10"))
        assertEquals("+15550101", CallerNumber.of("SIPS:+15550101@sip.example.com;transport=tls"))
        assertEquals("+15550102", CallerNumber.of("%2B15550102@192.0.2.10:5060"))
    }

    @Test
    fun plainNumbersAndTelAddressesPassThrough() {
        assertEquals("+1 555 0103", CallerNumber.of(" +1 555 0103 "))
        assertEquals("+15550104", CallerNumber.of("tel:+15550104"))
        assertNull(CallerNumber.of(null))
        assertNull(CallerNumber.of("  "))
        assertNull(CallerNumber.of("@192.0.2.10"))
        assertNull(CallerNumber.of("sip:"))
    }

    @Test
    fun addressesAndStandInsAreNotNames() {
        assertTrue(CallerNumber.isRealName("Sam Example"))
        assertFalse(CallerNumber.isRealName("5550100@192.0.2.10"))
        assertFalse(CallerNumber.isRealName("sip:5550100"))
        assertFalse(CallerNumber.isRealName("Unknown Caller ID"))
        assertFalse(CallerNumber.isRealName("unknown"))
        assertFalse(CallerNumber.isRealName(" "))
        assertFalse(CallerNumber.isRealName(null))
        assertEquals("Sam Example", CallerNumber.realName(" Sam Example "))
        assertNull(CallerNumber.realName("Unknown Caller ID"))
    }
}
