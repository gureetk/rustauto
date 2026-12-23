package ca.gureet.rustauto

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CertificateExpiryTest {
    private val toronto = ZoneId.of("America/Toronto")
    private val notAfter = Instant.parse("2027-03-04T17:00:00Z") // noon in Toronto

    private fun at(now: String) = CertificateExpiry.of(notAfter, Instant.parse(now), toronto)

    @Test
    fun countsCalendarDaysInThePhonesTimeZone() {
        val e = at("2026-12-16T21:00:00Z")
        assertEquals(LocalDate.of(2027, 3, 4), e.date)
        assertEquals(78, e.daysLeft)
        assertFalse(e.expired)
        assertEquals(CertificateExpiry.Level.OK, e.level)
    }

    @Test
    fun warnsWithinThirtyDays() {
        assertEquals(CertificateExpiry.Level.OK, at("2027-02-01T12:00:00Z").level) // 31 days
        val soon = at("2027-02-02T12:00:00Z")
        assertEquals(30, soon.daysLeft)
        assertEquals(CertificateExpiry.Level.SOON, soon.level)
    }

    @Test
    fun expiryDayBeforeAndAfterTheTime() {
        val morning = at("2027-03-04T14:00:00Z") // 9 am in Toronto
        assertEquals(0, morning.daysLeft)
        assertFalse(morning.expired)
        assertEquals(CertificateExpiry.Level.SOON, morning.level)

        val evening = at("2027-03-04T22:00:00Z")
        assertEquals(0, evening.daysLeft)
        assertTrue(evening.expired)
        assertEquals(CertificateExpiry.Level.EXPIRED, evening.level)
    }

    @Test
    fun pastExpiryCountsDaysAgo() {
        val e = at("2027-03-07T15:00:00Z")
        assertEquals(-3, e.daysLeft)
        assertTrue(e.expired)
        assertEquals(CertificateExpiry.Level.EXPIRED, e.level)
    }
}
