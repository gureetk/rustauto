package ca.gureet.rustauto.carhost

import ca.gureet.rustauto.overlay.DistanceUnit
import ca.gureet.rustauto.overlay.NavFormat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The map app's next turn, for a car that draws it itself
 * ([ca.gureet.rustauto.RustAuto.nativeSetTurn]).
 */
data class CarTurn(
    /** A `Maneuver.TYPE_*`; the car uses the same numbers. */
    val maneuver: Int,
    val exitNumber: Int?,
    val exitAngle: Int?,
    val road: String,
    val cue: String,
    /** The road the driver is on. */
    val currentRoad: String?,
    val distance: CarDistance,
    val seconds: Long?,
    val arrival: CarArrival?,
) {
    /** Leaves out the roads, the instruction and the destination, which say where the driver is. */
    override fun toString(): String = "CarTurn(maneuver=$maneuver)"
}

/** The end of the route ([ca.gureet.rustauto.RustAuto.nativeSetArrival]). */
data class CarArrival(
    /** The destination's address or name. */
    val place: String,
    val distance: CarDistance?,
    val seconds: Long?,
    /** The time of arrival, as text. */
    val clock: String?,
)

/** A distance in metres, and as the car should show it: a number and its unit. */
data class CarDistance(val meters: Int, val number: String, val unit: DistanceUnit) {
    companion object {
        /** Null for a value that can't be shown. */
        fun of(value: Double, unit: DistanceUnit, locale: Locale = Locale.getDefault()): CarDistance? =
            NavFormat.number(value, unit, locale)?.let { CarDistance((value * unit.meters).roundToInt(), it, unit) }
    }
}
