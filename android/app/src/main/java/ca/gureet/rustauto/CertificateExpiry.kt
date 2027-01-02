package ca.gureet.rustauto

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
    }
}
