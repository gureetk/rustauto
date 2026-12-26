package ca.gureet.rustauto.carhost

import android.content.Context
import android.text.format.DateFormat
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarText
import androidx.car.app.model.Distance
import androidx.car.app.navigation.model.Maneuver
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.car.app.navigation.model.Step
import androidx.car.app.navigation.model.TravelEstimate
import androidx.car.app.navigation.model.Trip
import ca.gureet.rustauto.overlay.AppImage
import ca.gureet.rustauto.overlay.DistanceUnit
import ca.gureet.rustauto.overlay.Eta
import ca.gureet.rustauto.overlay.Guidance
import ca.gureet.rustauto.overlay.ManeuverGlyph
import ca.gureet.rustauto.overlay.NavDisplay
import ca.gureet.rustauto.overlay.NavFormat
import ca.gureet.rustauto.overlay.StepCard

/**
 * Turns a car app's `NavigationTemplate` (and, where the template leaves
 * something out, its `Trip` from `updateTrip`) into the [NavDisplay] the
 * turn-card overlay draws. Loads the app's icons from its package.
 *
 * Android Auto draws the template's `RoutingInfo` and `TravelEstimate` on the
 * main screen; the `Trip` is meant for instrument clusters. So the template
 * comes first, and the trip only fills gaps.
 *
 * Main thread only.
 */
internal class NavigationReader(private val context: Context, private val content: AppContent) {
    /** The overlay's content for [template], or null if there's nothing to show. */
    fun read(template: NavigationTemplate, trip: Trip?): NavDisplay? {
        val guidance = when (val info = template.navigationInfo) {
            is RoutingInfo -> routing(info)
            is MessageInfo -> message(info)
            else -> trip?.let { routing(it) }
        }
        val estimate = template.destinationTravelEstimate ?: trip?.destinationTravelEstimates?.firstOrNull()
        val eta = estimate?.let { eta(it) }
        if (guidance == null && eta == null) return null
        return NavDisplay(guidance, eta, cardColor = color(template.backgroundColor))
    }

    /** The next turn of [trip] for the car, or null if it has none with a distance. */
    fun turn(trip: Trip): CarTurn? {
        val step = trip.steps.firstOrNull() ?: return null
        val estimate = trip.stepTravelEstimates.firstOrNull() ?: return null
        val distance = carDistance(estimate) ?: return null
        val maneuver = step.maneuver
        val road = content.text(step.road)
        val cue = content.text(step.cue)
        return CarTurn(
            maneuver = maneuver?.type ?: Maneuver.TYPE_UNKNOWN,
            exitNumber = maneuver?.roundaboutExitNumber?.takeIf { it > 0 },
            exitAngle = maneuver?.roundaboutExitAngle?.takeIf { it > 0 },
            // A car may show only one of the two.
            road = road ?: cue.orEmpty(),
            cue = cue ?: road.orEmpty(),
            currentRoad = content.text(trip.currentRoad),
            distance = distance,
            seconds = seconds(estimate),
            arrival = arrival(trip),
        )
    }

    /** The end of [trip], after any stops on the way. */
    private fun arrival(trip: Trip): CarArrival? {
        val destination = trip.destinations.lastOrNull() ?: return null
        val estimate = trip.destinationTravelEstimates.lastOrNull() ?: return null
        val place = content.text(destination.address) ?: content.text(destination.name) ?: return null
        return CarArrival(place, carDistance(estimate), seconds(estimate), clock(estimate))
    }

    private fun carDistance(estimate: TravelEstimate): CarDistance? =
        estimate.remainingDistance?.let { CarDistance.of(it.displayDistance, DistanceUnit.of(it.displayUnit)) }

    private fun seconds(estimate: TravelEstimate): Long? = estimate.remainingTimeSeconds.takeIf { it >= 0 }

    private fun clock(estimate: TravelEstimate): String? = estimate.arrivalTimeAtDestination?.let {
        NavFormat.clock(it.timeSinceEpochMillis, it.zoneOffsetSeconds, DateFormat.is24HourFormat(context))
    }

    private fun routing(info: RoutingInfo): Guidance.Routing = Guidance.Routing(
        current = info.currentStep?.let { step(it, info.currentDistance) },
        next = info.nextStep?.let { step(it, null) },
        // Lane guidance comes with the current step's image (RoutingInfo has none of its own).
        lanes = image(info.currentStep?.lanesImage),
        loading = info.isLoading,
    )

    private fun routing(trip: Trip): Guidance.Routing? {
        val steps = trip.steps
        val first = steps.firstOrNull()
        if (first == null && !trip.isLoading) return null
        return Guidance.Routing(
            current = first?.let { step(it, trip.stepTravelEstimates.firstOrNull()?.remainingDistance) },
            next = steps.getOrNull(1)?.let { step(it, null) },
            lanes = image(first?.lanesImage),
            loading = trip.isLoading,
        )
    }

    private fun message(info: MessageInfo): Guidance.Message? {
        val title = texts(info.title)
        val text = texts(info.text)
        if (title.isEmpty() && text.isEmpty()) return null
        return Guidance.Message(title, text, image(info.image))
    }

    private fun step(step: Step, distance: Distance?): StepCard {
        val maneuver = step.maneuver
        // The cue is what Android Auto shows on its turn card; the road name is for clusters.
        val text = texts(step.cue).ifEmpty { texts(step.road) }
        return StepCard(
            image = image(maneuver?.icon),
            glyph = glyph(maneuver),
            distance = distance?.let { distance(it) },
            text = text,
        )
    }

    private fun eta(estimate: TravelEstimate): Eta? {
        val time = seconds(estimate)?.let { NavFormat.duration(it) }
        val distance = estimate.remainingDistance?.let { distance(it) }
        val arrival = clock(estimate)
        if (time == null && distance == null && arrival == null) return null
        return Eta(
            remainingTime = time,
            remainingDistance = distance,
            arrival = arrival,
            timeColor = color(estimate.remainingTimeColor),
            distanceColor = color(estimate.remainingDistanceColor),
        )
    }

    private fun distance(distance: Distance): String? = content.distance(distance)

    private fun texts(text: CarText?): List<String> = content.texts(text)

    private fun image(icon: CarIcon?): AppImage? = content.image(icon)

    private fun color(color: CarColor?): Int? = content.color(color)

    companion object {
        /** A built-in arrow for [maneuver], used when its icon can't be loaded. */
        fun glyph(maneuver: Maneuver?): ManeuverGlyph {
            val type = maneuver?.type ?: return ManeuverGlyph.STRAIGHT
            fun arrow(angle: Int) = ManeuverGlyph(ManeuverGlyph.Shape.ARROW, angle)
            return when (type) {
                Maneuver.TYPE_KEEP_LEFT, Maneuver.TYPE_TURN_SLIGHT_LEFT, Maneuver.TYPE_ON_RAMP_SLIGHT_LEFT,
                Maneuver.TYPE_OFF_RAMP_SLIGHT_LEFT, Maneuver.TYPE_FORK_LEFT, Maneuver.TYPE_MERGE_LEFT,
                -> arrow(-45)
                Maneuver.TYPE_KEEP_RIGHT, Maneuver.TYPE_TURN_SLIGHT_RIGHT, Maneuver.TYPE_ON_RAMP_SLIGHT_RIGHT,
                Maneuver.TYPE_OFF_RAMP_SLIGHT_RIGHT, Maneuver.TYPE_FORK_RIGHT, Maneuver.TYPE_MERGE_RIGHT,
                -> arrow(45)
                Maneuver.TYPE_TURN_NORMAL_LEFT, Maneuver.TYPE_ON_RAMP_NORMAL_LEFT, Maneuver.TYPE_OFF_RAMP_NORMAL_LEFT,
                -> arrow(-90)
                Maneuver.TYPE_TURN_NORMAL_RIGHT, Maneuver.TYPE_ON_RAMP_NORMAL_RIGHT, Maneuver.TYPE_OFF_RAMP_NORMAL_RIGHT,
                -> arrow(90)
                Maneuver.TYPE_TURN_SHARP_LEFT, Maneuver.TYPE_ON_RAMP_SHARP_LEFT -> arrow(-135)
                Maneuver.TYPE_TURN_SHARP_RIGHT, Maneuver.TYPE_ON_RAMP_SHARP_RIGHT -> arrow(135)
                Maneuver.TYPE_U_TURN_LEFT, Maneuver.TYPE_ON_RAMP_U_TURN_LEFT ->
                    ManeuverGlyph(ManeuverGlyph.Shape.U_TURN, -180)
                Maneuver.TYPE_U_TURN_RIGHT, Maneuver.TYPE_ON_RAMP_U_TURN_RIGHT ->
                    ManeuverGlyph(ManeuverGlyph.Shape.U_TURN, 180)
                Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW, Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE,
                Maneuver.TYPE_ROUNDABOUT_ENTER_CCW, Maneuver.TYPE_ROUNDABOUT_EXIT_CCW,
                -> roundabout(maneuver, clockwise = false)
                Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW, Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW_WITH_ANGLE,
                Maneuver.TYPE_ROUNDABOUT_ENTER_CW, Maneuver.TYPE_ROUNDABOUT_EXIT_CW,
                -> roundabout(maneuver, clockwise = true)
                Maneuver.TYPE_DESTINATION, Maneuver.TYPE_DESTINATION_STRAIGHT, Maneuver.TYPE_DESTINATION_LEFT,
                Maneuver.TYPE_DESTINATION_RIGHT,
                -> ManeuverGlyph(ManeuverGlyph.Shape.DESTINATION)
                else -> ManeuverGlyph.STRAIGHT
            }
        }

        /**
         * The exit direction of a roundabout, in degrees clockwise from
         * straight ahead. The app gives the angle travelled around the
         * roundabout (counter-clockwise where traffic drives on the right),
         * or only the exit number.
         */
        private fun roundabout(maneuver: Maneuver, clockwise: Boolean): ManeuverGlyph {
            val travelled = maneuver.roundaboutExitAngle.takeIf { it in 1..360 }
                ?: maneuver.roundaboutExitNumber.takeIf { it > 0 }?.let { (it * 90).coerceAtMost(315) }
                ?: 180
            val heading = if (clockwise) travelled - 180 else 180 - travelled
            return ManeuverGlyph(ManeuverGlyph.Shape.ROUNDABOUT, heading)
        }
    }
}
