package ca.gureet.rustauto

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun readsTheLeafCertificatesExpiryFromPem() {
        // An X.509 v1 certificate, like a phone certificate, followed by a CA.
        val chain = (LEAF + "\n" + CA + "\n").toByteArray()
        assertEquals(Instant.parse("2029-02-23T21:52:23Z"), CertificateExpiry.notAfter(chain))
        assertEquals(Instant.parse("2035-03-04T21:52:23Z"), CertificateExpiry.notAfter(CA.toByteArray()))
    }

    @Test
    fun unreadablePemGivesNull() {
        assertNull(CertificateExpiry.notAfter("not a certificate".toByteArray()))
        assertNull(CertificateExpiry.notAfter(ByteArray(0)))
        assertNull(CertificateExpiry.notAfter(LEAF.substring(0, 200).toByteArray()))
    }

    private companion object {
        // Test certificates made with openssl for this test only; their keys were thrown away.
        val LEAF = """
            -----BEGIN CERTIFICATE-----
            MIICwzCCAasCFCue4eBa2lMDEkU1tBwAnUlyxKfGMA0GCSqGSIb3DQEBCwUAMB4x
            HDAaBgNVBAMME3J1c3RhdXRvIHRlc3QgcGhvbmUwHhcNMjYxMjE2MjE1MjIzWhcN
            MjkwMjIzMjE1MjIzWjAeMRwwGgYDVQQDDBNydXN0YXV0byB0ZXN0IHBob25lMIIB
            IjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAj7u+MXJyScQk9ysWDXFIvvpF
            HBEnnQkma7YUdc9sBpoBJf0eJpxDAX+qlftmHZZx8evCsB9Q9kbR2MF00alxD5CO
            h/1zJ3r3Au5f1+3rr9xTKIgc0BRfLsjaAIa8/HlaqrAvg9KJ5UmkoyO2lrVOtyMC
            4ZywoRZd7MNpNNezDR7FPFLxlO0LHtz68Wo9EUL8nVpy5+u3lErLfyCB+7ewSoew
            G0buakym4xZGOv27A98KH/E0nTXPURy2DnWxFe+YDnG8TP35qCRENVX1lLrPTbwS
            ciLKht4LJpGe8Bsi/FZKK40s6h0Suz+MPJs0hVVxltGyZCjwL+ZLpZAJt8tJ4wID
            AQABMA0GCSqGSIb3DQEBCwUAA4IBAQACMDmN1wM1oU2h0Lu4XldRR7gjljjxOzaw
            +CQqlIYI2pkxa1uUiLzLn43U2Ksa8G90WBJFWfvBshKXfcBD8Ae1T6xx5FPP9yvJ
            yFiSG4Q2dZ+3UoCKIVvkIaj7wmXODqi5dq195DeYBxUSt1ycVnR90p5IfvlJ/Rq7
            P8mHm+E2FwNl74XZ92jq4Aj4xjyDramMSuVVZqzeXnMcmMikIRaS+HpJ2Qa2F+uL
            Hb+77BjPQvUGtk+/Itg+ou3uqlg/6lQw2B/nPfEZ+fZCq2VeAB0707lCem55GjJv
            5Vqb9/j5rQ8i3G+SuD7ClviBEmeTaP8cAfkVcn7q48vPAWGy376O
            -----END CERTIFICATE-----
        """.trimIndent()

        val CA = """
            -----BEGIN CERTIFICATE-----
            MIIDFzCCAf+gAwIBAgIUcZxOL3Y50zjLEzIAB1YXxsvyVa0wDQYJKoZIhvcNAQEL
            BQAwGzEZMBcGA1UEAwwQcnVzdGF1dG8gdGVzdCBDQTAeFw0yNjEyMTYyMTUyMjNa
            Fw0zNTAzMDQyMTUyMjNaMBsxGTAXBgNVBAMMEHJ1c3RhdXRvIHRlc3QgQ0EwggEi
            MA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQCLXKJVu7xHq67BhE8wXQnrTzSI
            1tmYXXdhVZjyjkHiQ0vj9Eb2ecmUUjS4bxzSNBc6d1qlJNLb+x9nER6BQJTyGJkG
            Udo90muAaCVS1OY9qQBDW6b+T/O/HQ7mWszg2K9l26uGl57sXgj/7Vm0eIqZk+df
            YwQsYMSpv4Ii+rVa9TZ0PUWZAsdnXJxeOgXvc9xHqpZ863LoLS1C1IEvWPk4nFvZ
            kfCBEm/aoaNP5b6KvQoclUB7p1fu/EQtyicWyyNlsRrDgb1y8gIh8nhhB6O8yB+F
            0ZgrbTnqLlSfupJvGYYX28oClytb0KFHHcKSgxFfaobCW2NKGjXL7o2DsTxVAgMB
            AAGjUzBRMB0GA1UdDgQWBBTl8sZH7pRNs/AtOobF3VVlh0IydTAfBgNVHSMEGDAW
            gBTl8sZH7pRNs/AtOobF3VVlh0IydTAPBgNVHRMBAf8EBTADAQH/MA0GCSqGSIb3
            DQEBCwUAA4IBAQBliWk5g6GPgWKwSRe3BKs52oumMKFHq3fR2lTHeeHk8xQTH1KO
            7agNyPdnSuIzUBW52GGkzpLzQ/DkN54PahAntdqO4eIa11UFqCeeHU8T862NpyEL
            D+rse/i390m+UnDaNNq5V5eA9pmhefqMtBlDUTyN4S+GPUXvOD11hCqdESTNY/kz
            r8XYXX44LUUC0k7wNFw8wdGEdMUK+D9Q2KmEMuRqIzH3lxfkcMCvgEYlj+6hPe1X
            lNxgn8Hxb4iNZWzSFVAhJo5za4YALBEOnr19/cNVL36fomJLPNTFiox0P0G1bwWD
            50HBbB5aV3fj7zjXdAo6Xa+mNDyS+xkXdpV2
            -----END CERTIFICATE-----
        """.trimIndent()
    }
}
