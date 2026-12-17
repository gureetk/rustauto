package ca.gureet.rustauto.carhost

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.text.Spanned
import android.util.Log
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarIconSpan
import androidx.car.app.model.CarText
import androidx.car.app.model.Distance
import androidx.car.app.model.DistanceSpan
import androidx.car.app.model.DurationSpan
import androidx.core.graphics.drawable.IconCompat
import ca.gureet.rustauto.overlay.AppImage
import ca.gureet.rustauto.overlay.DistanceUnit
import ca.gureet.rustauto.overlay.NavFormat
import ca.gureet.rustauto.template.RouteInfo

/**
 * Reads the pieces every template is made of (text with distance and
 * duration spans, icons from the app's package, colours) into what
 * rustauto draws. Shared by the turn cards ([NavigationReader]) and the
 * app's other screens ([TemplateReader]).
 *
 * Main thread only.
 */
internal class AppContent(private val context: Context) {
    /** Icons from the app's resources, by package and id. Apps resend the same few icons with every template. */
    private val resourceIcons = object : LinkedHashMap<String, Drawable>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Drawable>?): Boolean = size > MAX_CACHED_ICONS
    }
    private var iconFailures = 0

    fun clearCache() {
        resourceIcons.clear()
    }

    /**
     * The text and its shorter variants, longest first, as plain strings.
     * Distance and duration spans are written out; icon spans are dropped.
     */
    fun texts(text: CarText?): List<String> {
        if (text == null || text.isEmpty()) return emptyList()
        return (listOf(text.toCharSequence()) + text.variants)
            .map { plain(it) }
            .filter { it.isNotBlank() }
            .distinct()
    }

    /** The text's main form as a plain string, or null if it's empty. */
    fun text(text: CarText?): String? = texts(text).firstOrNull()

    fun plain(value: CharSequence): String {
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

    /**
     * The first duration and distance spans in [texts], written out, and
     * what each text says besides them; null when there are no such spans.
     * A route preview's rows carry their time and distance this way.
     */
    fun route(texts: List<CarText?>): RouteInfo? {
        var duration: String? = null
        var length: String? = null
        val notes = mutableListOf<String>()
        for (text in texts) {
            if (text == null || text.isEmpty()) continue
            val value = text.toCharSequence()
            val spans = if (value is Spanned) {
                value.getSpans(0, value.length, Any::class.java)
                    .filter { it is DistanceSpan || it is DurationSpan || it is CarIconSpan }
                    .sortedBy { value.getSpanStart(it) }
            } else {
                emptyList()
            }
            val rest = StringBuilder()
            var index = 0
            for (span in spans) {
                val spanned = value as Spanned
                val start = spanned.getSpanStart(span)
                val end = spanned.getSpanEnd(span)
                if (start < index || end < start) continue
                rest.append(value, index, start).append(' ')
                when (span) {
                    is DurationSpan -> if (duration == null) duration = NavFormat.duration(span.durationSeconds)
                    is DistanceSpan -> if (length == null) length = distance(span.distance)
                    else -> Unit
                }
                index = end
            }
            rest.append(value, index, value.length)
            RouteInfo.note(rest.toString())?.let { notes += it }
        }
        if (duration == null && length == null) return null
        return RouteInfo(duration, length, notes)
    }

    fun distance(distance: Distance): String? {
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

    /** The app's icon, loaded, with the tint it asked for; null for a standard icon or one that won't load. */
    fun image(icon: CarIcon?): AppImage? {
        val compat = icon?.icon ?: return null
        val drawable = try {
            loadDrawable(compat)
        } catch (e: Exception) {
            if (iconFailures++ < MAX_LOGGED_FAILURES) Log.w(CarAppBridge.TAG, "couldn't load an icon from the app: $e")
            null
        } ?: return null
        return AppImage(drawable, color(icon.tint), resourceName(compat))
    }

    /** An icon resource's entry name, such as "ic_car_search", or null. */
    private fun resourceName(icon: IconCompat): String? = if (icon.type != IconCompat.TYPE_RESOURCE) {
        null
    } else {
        resourceNames.getOrPut("${icon.resPackage}:${icon.resId}") {
            try {
                context.packageManager.getResourcesForApplication(icon.resPackage).getResourceEntryName(icon.resId)
            } catch (e: Exception) {
                ""
            }
        }.ifEmpty { null }
    }

    private val resourceNames = HashMap<String, String>()

    private fun loadDrawable(icon: IconCompat): Drawable? {
        if (icon.type != IconCompat.TYPE_RESOURCE) return icon.loadDrawable(context)
        val key = "${icon.resPackage}:${icon.resId}"
        resourceIcons[key]?.let { return it }
        // Loads from the app's package; it's visible to rustauto through the
        // <queries> entry for car app services.
        return icon.loadDrawable(context)?.also { resourceIcons[key] = it }
    }

    /**
     * An app colour as ARGB for a dark screen. Custom colours use their dark
     * variant; the standard ones use Android Auto-like shades.
     */
    fun color(color: CarColor?): Int? = if (color == null) null else when (color.type) {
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

    /**
     * An app colour for a button's background: stronger shades than
     * [color], which is meant for text and icons on the dark cards.
     */
    fun background(color: CarColor?): Int? = if (color == null) null else when (color.type) {
        CarColor.TYPE_DEFAULT -> null
        CarColor.TYPE_CUSTOM -> color.colorDark
        CarColor.TYPE_PRIMARY, CarColor.TYPE_BLUE -> BLUE_BACKGROUND
        CarColor.TYPE_SECONDARY -> SECONDARY_BACKGROUND
        CarColor.TYPE_RED -> RED_BACKGROUND
        CarColor.TYPE_GREEN -> GREEN_BACKGROUND
        CarColor.TYPE_YELLOW -> YELLOW_BACKGROUND
        else -> null
    }

    companion object {
        private const val MAX_CACHED_ICONS = 64
        private const val MAX_LOGGED_FAILURES = 5

        private val PRIMARY = Color.rgb(138, 180, 248)
        private val SECONDARY = Color.rgb(120, 217, 236)
        private val RED = Color.rgb(242, 139, 130)
        private val GREEN = Color.rgb(129, 201, 149)
        private val BLUE = Color.rgb(138, 180, 248)
        private val YELLOW = Color.rgb(253, 214, 99)

        private val BLUE_BACKGROUND = Color.rgb(26, 115, 232)
        private val SECONDARY_BACKGROUND = Color.rgb(18, 132, 150)
        private val RED_BACKGROUND = Color.rgb(217, 48, 37)
        private val GREEN_BACKGROUND = Color.rgb(30, 142, 62)
        private val YELLOW_BACKGROUND = Color.rgb(242, 153, 0)
    }
}
