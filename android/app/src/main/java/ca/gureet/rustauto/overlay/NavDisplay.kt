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

    /**
     * What's showing, for logcat. Only the kind of card: the logs get
     * shared, and turns, distances and arrival times say where the driver went.
     */
    fun stage(): String {
        val card = when (guidance) {
            null -> "no turn card"
            is Guidance.Routing -> if (guidance.loading) "loading" else "turn card"
            is Guidance.Message -> "message"
        }
        return if (eta != null) "$card, ETA card" else card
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
    /** Distance to the maneuver, e.g. "250 m". Only for the current step. */
    val distance: String?,
    /**
     * What to say: the app's cue ("Turn left onto Main St") or road name,
     * followed by the shorter variants the app gave. The painter uses the
     * first one that fits.
     */
    val text: List<String>,
)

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

    companion object {
        val STRAIGHT = ManeuverGlyph(Shape.ARROW, 0)
    }
}
