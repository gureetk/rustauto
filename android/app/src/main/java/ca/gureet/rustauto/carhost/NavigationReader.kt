package ca.gureet.rustauto.carhost

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.text.Spanned
import android.text.format.DateFormat
import android.util.Log
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarIconSpan
import androidx.car.app.model.CarText
import androidx.car.app.model.Distance
import androidx.car.app.model.DistanceSpan
import androidx.car.app.model.DurationSpan
import androidx.car.app.navigation.model.Maneuver
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.car.app.navigation.model.Step
import androidx.car.app.navigation.model.TravelEstimate
import androidx.car.app.navigation.model.Trip
import androidx.core.graphics.drawable.IconCompat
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
internal class NavigationReader(private val context: Context) {
    /** Icons from the app's resources, by package and id. Apps resend the same few icons every second. */
    private val resourceIcons = object : LinkedHashMap<String, Drawable>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Drawable>?): Boolean = size > MAX_CACHED_ICONS
    }
    private var iconFailures = 0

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

    fun clearCache() {
        resourceIcons.clear()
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
            maneuverType = maneuver?.type ?: Maneuver.TYPE_UNKNOWN,
            distance = distance?.let { distance(it) },
            text = text,
        )
    }

    private fun eta(estimate: TravelEstimate): Eta? {
        val time = estimate.remainingTimeSeconds.takeIf { it >= 0 }?.let { NavFormat.duration(it) }
        val distance = estimate.remainingDistance?.let { distance(it) }
        val arrival = estimate.arrivalTimeAtDestination?.let {
            NavFormat.clock(it.timeSinceEpochMillis, it.zoneOffsetSeconds, DateFormat.is24HourFormat(context))
        }
        if (time == null && distance == null && arrival == null) return null
        return Eta(
            remainingTime = time,
            remainingDistance = distance,
            arrival = arrival,
            timeColor = color(estimate.remainingTimeColor),
            distanceColor = color(estimate.remainingDistanceColor),
        )
    }

    private fun distance(distance: Distance): String? {
        val unit = when (distance.displayUnit) {
            Distance.UNIT_METERS -> DistanceUnit.METERS
            Distance.UNIT_KILOMETERS -> DistanceUnit.KILOMETERS
            Distance.UNIT_KILOMETERS_P1 -> DistanceUnit.KILOMETERS_P1
            Distance.UNIT_MILES -> DistanceUnit.MILES
            Distance.UNIT_MILES_P1 -> DistanceUnit.MILES_P1
            Distance.UNIT_FEET -> DistanceUnit.FEET
            Distance.UNIT_YARDS -> DistanceUnit.YARDS
            else -> DistanceUnit.METERS
        }
        return NavFormat.distance(distance.displayDistance, unit)
    }

    /**
     * The text and its shorter variants, longest first, as plain strings.
     * Distance and duration spans are written out; icon spans are dropped.
     */
    private fun texts(text: CarText?): List<String> {
        if (text == null || text.isEmpty()) return emptyList()
        return (listOf(text.toCharSequence()) + text.variants)
            .map { plain(it) }
            .filter { it.isNotBlank() }
            .distinct()
    }

    private fun plain(value: CharSequence): String {
        if (value !is Spanned) return value.toString().trim()
        val spans = value.getSpans(0, value.length, Any::class.java)
            .filter { it is DistanceSpan || it is DurationSpan || it is CarIconSpan }
            .sortedBy { value.getSpanStart(it) }
        if (spans.isEmpty()) return value.toString().trim()
        val out = StringBuilder()
        var index = 0
        for (span in spans) {
            val start = value.getSpanStart(span)
            val end = value.getSpanEnd(span)
            if (start < index || end < start) continue
            out.append(value, index, start)
            when (span) {
                is DistanceSpan -> out.append(distance(span.distance).orEmpty())
                is DurationSpan -> out.append(NavFormat.duration(span.durationSeconds).orEmpty())
                else -> Unit
            }
            index = end
        }
        out.append(value, index, value.length)
        return out.toString().replace(Regex("\\s+"), " ").trim()
    }

    private fun image(icon: CarIcon?): AppImage? {
        val compat = icon?.icon ?: return null
        val drawable = try {
            loadDrawable(compat)
        } catch (e: Exception) {
            if (iconFailures++ < MAX_LOGGED_FAILURES) Log.w(CarAppBridge.TAG, "couldn't load an icon from the app: $e")
            null
        } ?: return null
        return AppImage(drawable, color(icon.tint))
    }

    private fun loadDrawable(icon: IconCompat): Drawable? {
        if (icon.type != IconCompat.TYPE_RESOURCE) return icon.loadDrawable(context)
        val key = "${icon.resPackage}:${icon.resId}"
        resourceIcons[key]?.let { return it }
        // Loads from the app's package; it's visible to rustauto through the
        // <queries> entry for car app services.
        return icon.loadDrawable(context)?.also { resourceIcons[key] = it }
    }

    /**
     * An app colour as ARGB for a dark card. Custom colours use their dark
     * variant; the standard ones use Android Auto-like shades.
     */
    private fun color(color: CarColor?): Int? = if (color == null) null else when (color.type) {
        CarColor.TYPE_DEFAULT -> null
        CarColor.TYPE_CUSTOM -> color.colorDark
        CarColor.TYPE_PRIMARY -> PRIMARY
        CarColor.TYPE_SECONDARY -> SECONDARY
        CarColor.TYPE_RED -> RED
        CarColor.TYPE_GREEN -> GREEN
        CarColor.TYPE_BLUE -> BLUE
        CarColor.TYPE_YELLOW -> YELLOW
        else -> null
    }

    companion object {
        private const val MAX_CACHED_ICONS = 32
        private const val MAX_LOGGED_FAILURES = 5

        private val PRIMARY = Color.rgb(138, 180, 248)
        private val SECONDARY = Color.rgb(120, 217, 236)
        private val RED = Color.rgb(242, 139, 130)
        private val GREEN = Color.rgb(129, 201, 149)
        private val BLUE = Color.rgb(138, 180, 248)
        private val YELLOW = Color.rgb(253, 214, 99)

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
