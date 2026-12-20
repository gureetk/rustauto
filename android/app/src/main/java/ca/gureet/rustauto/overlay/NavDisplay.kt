package ca.gureet.rustauto.overlay

import android.graphics.drawable.Drawable

/**
 * What the turn-card overlay shows, read from the car app's
 * `NavigationTemplate` (and its trip data) by `carhost/NavigationReader`.
 * Text is already formatted; images are already loaded.
 */
data class NavDisplay(
    val guidance: Guidance?,
    val eta: Eta?,
    /** The app's background colour for the turn card (ARGB), if it set one. */
    val cardColor: Int? = null,
) {
    val parts: OverlayParts
        get() {
            val routing = guidance as? Guidance.Routing
            return OverlayParts(
                guidance = guidance != null,
                next = routing?.next != null,
                lanes = routing?.lanes != null,
                eta = eta != null,
            )
        }

    /** One line for logcat, without the distances and times that change every second. */
    fun summary(): String = buildString {
        when (guidance) {
            null -> append("no turn card")
            is Guidance.Routing -> {
                val current = guidance.current
                when {
                    guidance.loading -> append("loading route")
                    current == null -> append("no step")
                    else -> append(current.summary())
                }
                guidance.next?.let { append("; then ").append(it.summary()) }
                if (guidance.lanes != null) append("; lanes image")
            }
            is Guidance.Message -> append("message \"${guidance.title.firstOrNull().orEmpty()}\"")
        }
        if (eta != null) append("; ETA card")
    }

    /** [summary] plus the distances and times. */
    fun describe(): String = buildString {
        append(summary())
        val current = (guidance as? Guidance.Routing)?.current
        current?.distance?.let { append("; in ").append(it) }
        eta?.let { e ->
            append("; ETA ")
            append(listOfNotNull(e.remainingTime, e.remainingDistance, e.arrival?.let { "arrive $it" }).joinToString(", "))
        }
    }
}

/** The turn card's content. */
sealed interface Guidance {
    /** Turn-by-turn: the next maneuver, the one after it, and lane guidance. */
    data class Routing(
        val current: StepCard?,
        val next: StepCard?,
        val lanes: AppImage?,
        val loading: Boolean,
    ) : Guidance

    /** A message instead of a maneuver, e.g. "Calculating route" or "Arrived". */
    data class Message(
        val title: List<String>,
        val text: List<String>,
        val image: AppImage?,
    ) : Guidance
}

/** One maneuver. */
data class StepCard(
    /** The app's maneuver icon, if it could be loaded. */
    val image: AppImage?,
    /** Drawn instead of [image] when there's no image. */
    val glyph: ManeuverGlyph,
    /** `Maneuver.getType()`, for the log. */
    val maneuverType: Int,
    /** Distance to the maneuver, e.g. "250 m". Only for the current step. */
    val distance: String?,
    /**
     * What to say: the app's cue ("Turn left onto Main St") or road name,
     * followed by the shorter variants the app gave. The painter uses the
     * first one that fits.
     */
    val text: List<String>,
) {
    fun summary(): String = "maneuver $maneuverType (${glyph.describe()})" +
        (if (text.isNotEmpty()) ", with text" else "") +
        (if (image == null) ", built-in arrow" else "")
}

/** Time, distance and arrival at the destination. */
data class Eta(
    val remainingTime: String?,
    val remainingDistance: String?,
    val arrival: String?,
    /** Colours the app asked for (ARGB), e.g. red for heavy traffic. */
    val timeColor: Int? = null,
    val distanceColor: Int? = null,
)

/**
 * An image from the car app, and the tint it asked for (ARGB), if any.
 * Equal when it's the same loaded drawable, so an unchanged display isn't
 * painted again.
 */
data class AppImage(
    val drawable: Drawable,
    val tint: Int?,
    /** The resource's name in the app ("ic_car_search"), when the icon is one; tells untitled buttons apart. */
    val name: String? = null,
)

/**
 * A simple arrow rustauto draws itself when the app's maneuver icon can't be
 * loaded. [angle] is the direction to leave in, in degrees clockwise from
 * straight ahead (-90 is a left turn). For [Shape.U_TURN] only its sign
 * matters (negative turns left).
 */
data class ManeuverGlyph(val shape: Shape, val angle: Int = 0) {
    enum class Shape { ARROW, U_TURN, ROUNDABOUT, DESTINATION }

    fun describe(): String = when (shape) {
        Shape.ARROW -> when {
            angle == 0 -> "straight"
            angle < 0 -> "left ${-angle}°"
            else -> "right $angle°"
        }
        Shape.U_TURN -> if (angle < 0) "U-turn left" else "U-turn right"
        Shape.ROUNDABOUT -> "roundabout, exit at $angle°"
        Shape.DESTINATION -> "destination"
    }

    companion object {
        val STRAIGHT = ManeuverGlyph(Shape.ARROW, 0)
    }
}
