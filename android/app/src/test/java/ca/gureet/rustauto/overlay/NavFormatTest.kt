package ca.gureet.rustauto.overlay

import androidx.car.app.model.Distance
import ca.gureet.rustauto.carhost.CarDistance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class NavFormatTest {
    @Test
    fun wholeUnitsAreRounded() {
        assertEquals("250 m", NavFormat.distance(250.0, DistanceUnit.METERS, Locale.US))
        assertEquals("4 km", NavFormat.distance(3.6, DistanceUnit.KILOMETERS, Locale.US))
        assertEquals("12 mi", NavFormat.distance(12.2, DistanceUnit.MILES, Locale.US))
        assertEquals("500 ft", NavFormat.distance(500.0, DistanceUnit.FEET, Locale.US))
        assertEquals("300 yd", NavFormat.distance(300.0, DistanceUnit.YARDS, Locale.US))
    }

    @Test
    fun oneDecimalUnitsKeepOneDecimalInTheLocale() {
        assertEquals("1.2 km", NavFormat.distance(1.24, DistanceUnit.KILOMETERS_P1, Locale.US))
        assertEquals("1,2 km", NavFormat.distance(1.24, DistanceUnit.KILOMETERS_P1, Locale.GERMANY))
        assertEquals("0.5 mi", NavFormat.distance(0.5, DistanceUnit.MILES_P1, Locale.US))
        assertEquals("3.0 km", NavFormat.distance(3.0, DistanceUnit.KILOMETERS_P1, Locale.US))
    }

    @Test
    fun theCarGetsMetresAndANumberWithoutItsUnit() {
        assertEquals(CarDistance(250, "250", DistanceUnit.METERS), CarDistance.of(250.0, DistanceUnit.METERS, Locale.US))
        assertEquals(CarDistance(1200, "1.2", DistanceUnit.KILOMETERS_P1), CarDistance.of(1.2, DistanceUnit.KILOMETERS_P1, Locale.US))
        assertEquals(CarDistance(805, "0.5", DistanceUnit.MILES_P1), CarDistance.of(0.5, DistanceUnit.MILES_P1, Locale.US))
        assertEquals(CarDistance(152, "500", DistanceUnit.FEET), CarDistance.of(500.0, DistanceUnit.FEET, Locale.US))
        assertNull(CarDistance.of(Double.NaN, DistanceUnit.METERS))
    }

    @Test
    fun unitsHaveTheCarAppLibrarysNumbers() {
        val library = mapOf(
            Distance.UNIT_METERS to DistanceUnit.METERS,
            Distance.UNIT_KILOMETERS to DistanceUnit.KILOMETERS,
            Distance.UNIT_KILOMETERS_P1 to DistanceUnit.KILOMETERS_P1,
            Distance.UNIT_MILES to DistanceUnit.MILES,
            Distance.UNIT_MILES_P1 to DistanceUnit.MILES_P1,
            Distance.UNIT_FEET to DistanceUnit.FEET,
            Distance.UNIT_YARDS to DistanceUnit.YARDS,
        )
        assertEquals(DistanceUnit.entries.toSet(), library.values.toSet())
        library.forEach { (code, unit) -> assertEquals(unit, DistanceUnit.of(code)) }
        assertEquals(DistanceUnit.METERS, DistanceUnit.of(99))
    }

    @Test
    fun badDistancesAreNotShown() {
        assertNull(NavFormat.distance(Double.NaN, DistanceUnit.METERS))
        assertNull(NavFormat.distance(Double.POSITIVE_INFINITY, DistanceUnit.METERS))
        assertNull(NavFormat.distance(-1.0, DistanceUnit.METERS))
        assertNull(NavFormat.distance(5e6, DistanceUnit.KILOMETERS))
    }

    @Test
    fun durationsRoundToMinutes() {
        assertEquals("1 min", NavFormat.duration(0))
        assertEquals("1 min", NavFormat.duration(29))
        assertEquals("2 min", NavFormat.duration(90))
        assertEquals("59 min", NavFormat.duration(59 * 60L))
        assertEquals("1 h", NavFormat.duration(3600))
        assertEquals("1 h 5 min", NavFormat.duration(3900))
        assertEquals("1 d 1 h", NavFormat.duration(90_000))
        assertEquals("2 d", NavFormat.duration(2 * 86_400L))
        assertNull(NavFormat.duration(-1))
    }

    @Test
    fun clockUsesTheZoneOffset() {
        // 2023-11-14T22:13:20Z
        val t = 1_700_000_000_000L
        assertEquals("22:13", NavFormat.clock(t, 0, use24Hour = true, locale = Locale.US))
        assertEquals("17:13", NavFormat.clock(t, -5 * 3600, use24Hour = true, locale = Locale.US))
        assertEquals("5:13 PM", NavFormat.clock(t, -5 * 3600, use24Hour = false, locale = Locale.US))
        assertEquals("03:43", NavFormat.clock(t, 5 * 3600 + 1800, use24Hour = true, locale = Locale.US))
    }

    @Test
    fun midnightAndNoonInTwelveHourTime() {
        assertEquals("12:00 AM", NavFormat.clock(0, 0, use24Hour = false, locale = Locale.US))
        assertEquals("12:30 PM", NavFormat.clock(12 * 3_600_000L + 30 * 60_000L, 0, use24Hour = false, locale = Locale.US))
        assertEquals("00:00", NavFormat.clock(0, 0, use24Hour = true, locale = Locale.US))
    }
}
