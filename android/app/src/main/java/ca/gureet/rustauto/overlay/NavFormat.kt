package ca.gureet.rustauto.overlay

import java.text.DateFormatSymbols
import java.util.Locale
import kotlin.math.roundToLong

/**
 * The units a car app gives distances in. [code] is the `UNIT_*` of
 * `androidx.car.app.model.Distance`, which the car uses too.
 */
enum class DistanceUnit(val code: Int, val label: String, val decimals: Int, val meters: Double) {
    METERS(1, "m", 0, 1.0),
    KILOMETERS(2, "km", 0, 1000.0),
    KILOMETERS_P1(3, "km", 1, 1000.0),
    MILES(4, "mi", 0, 1609.344),
    MILES_P1(5, "mi", 1, 1609.344),
    FEET(6, "ft", 0, 0.3048),
    YARDS(7, "yd", 0, 0.9144),
    ;

    companion object {
        /** The unit for [code], or metres for one this version doesn't know. */
        fun of(code: Int): DistanceUnit = entries.firstOrNull { it.code == code } ?: METERS
    }
}

/**
 * Text for the turn cards. Pure functions, so they're unit tested on the JVM.
 * The car app has already picked the unit and rounding it wants shown; these
 * only print it.
 */
object NavFormat {
    /** "250 m", "1.2 km", "0.5 mi". Null for a value that can't be shown. */
    fun distance(value: Double, unit: DistanceUnit, locale: Locale = Locale.getDefault()): String? =
        number(value, unit, locale)?.let { "$it ${unit.label}" }

    /** [distance] without the unit. */
    fun number(value: Double, unit: DistanceUnit, locale: Locale = Locale.getDefault()): String? {
        if (!value.isFinite() || value < 0.0 || value > MAX_DISTANCE) return null
        return if (unit.decimals == 0) {
            value.roundToLong().toString()
        } else {
            String.format(locale, "%.${unit.decimals}f", value)
        }
    }

    /** "45 min", "1 h 5 min", "2 h", "1 d 3 h". Under a minute shows as "1 min". */
    fun duration(seconds: Long): String? {
        if (seconds < 0) return null
        val minutes = ((seconds + 30) / 60).coerceAtLeast(1)
        val days = minutes / MINUTES_PER_DAY
        val hours = (minutes % MINUTES_PER_DAY) / 60
        val mins = minutes % 60
        return when {
            days > 0 -> if (hours > 0) "$days d $hours h" else "$days d"
            hours > 0 -> if (mins > 0) "$hours h $mins min" else "$hours h"
            else -> "$mins min"
        }
    }

    /**
     * Clock time at [epochMillis] in a zone [zoneOffsetSeconds] from UTC:
     * "14:05" or "2:05 PM".
     */
    fun clock(epochMillis: Long, zoneOffsetSeconds: Int, use24Hour: Boolean, locale: Locale = Locale.getDefault()): String {
        val localMinutes = Math.floorDiv(epochMillis + zoneOffsetSeconds * 1000L, 60_000L)
        val minuteOfDay = Math.floorMod(localMinutes, MINUTES_PER_DAY.toLong()).toInt()
        val hour = minuteOfDay / 60
        val minute = minuteOfDay % 60
        if (use24Hour) return String.format(locale, "%02d:%02d", hour, minute)
        val amPm = DateFormatSymbols.getInstance(locale).amPmStrings
        val marker = amPm.getOrNull(if (hour < 12) 0 else 1) ?: if (hour < 12) "AM" else "PM"
        val hour12 = if (hour % 12 == 0) 12 else hour % 12
        return String.format(locale, "%d:%02d %s", hour12, minute, marker)
    }

    private const val MINUTES_PER_DAY = 24 * 60
    private const val MAX_DISTANCE = 1_000_000.0
}
