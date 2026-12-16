package ca.gureet.rustauto

import java.io.ByteArrayInputStream
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * When the imported phone certificate expires, for the line under it in the
 * app: the [date] in the phone's time zone, how many calendar days are left
 * ([daysLeft], negative once past), and whether to warn.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
data class CertificateExpiry(
    val date: LocalDate,
    val daysLeft: Long,
    val expired: Boolean,
) {
    enum class Level {
        OK,

        /** Within [WARN_DAYS] days. */
        SOON,
        EXPIRED,
    }

    val level: Level
        get() = when {
            expired -> Level.EXPIRED
            daysLeft <= WARN_DAYS -> Level.SOON
            else -> Level.OK
        }

    companion object {
        /** Warn this many days before the certificate expires. */
        const val WARN_DAYS = 30L

        fun of(notAfter: Instant, now: Instant, zone: ZoneId): CertificateExpiry {
            val date = notAfter.atZone(zone).toLocalDate()
            val today = now.atZone(zone).toLocalDate()
            return CertificateExpiry(
                date = date,
                daysLeft = ChronoUnit.DAYS.between(today, date),
                expired = !now.isBefore(notAfter),
            )
        }

        /**
         * The expiry time of the first (leaf) certificate in [pem], or null
         * if it can't be read. This is the certificate the phone presents to
         * the car; Rust reads the same field when it imports the identity.
         */
        fun notAfter(pem: ByteArray): Instant? = try {
            CertificateFactory.getInstance("X.509")
                .generateCertificates(ByteArrayInputStream(pem))
                .firstOrNull()
                ?.let { it as? X509Certificate }
                ?.notAfter
                ?.toInstant()
        } catch (e: CertificateException) {
            null
        } catch (e: RuntimeException) {
            null
        }
    }
}
