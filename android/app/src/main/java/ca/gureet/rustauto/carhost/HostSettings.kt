package ca.gureet.rustauto.carhost

import android.content.ComponentName
import android.content.Context

/** What the car screen shows during a session. */
sealed interface VideoSourceChoice {
    /** The Milestone 1 colour-bar test pattern; no car app. */
    data object TestPattern : VideoSourceChoice

    /** A car app's own surface (its map, for a navigation app). */
    data class CarApp(val component: ComponentName, val label: String) : VideoSourceChoice
}

/**
 * The user's choice of navigation app, kept in shared preferences. With no
 * choice saved, the first installed navigation app is used (Vela Maps if it's
 * there), and the test pattern if there are none.
 */
object HostSettings {
    private const val PREFS = "host_settings"
    private const val KEY_SOURCE = "video_source"
    private const val TEST_PATTERN = "test_pattern"

    fun load(context: Context): VideoSourceChoice {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SOURCE, null)
        if (saved == TEST_PATTERN) return VideoSourceChoice.TestPattern
        val apps = CarApps.installed(context)
        val wanted = saved?.let { ComponentName.unflattenFromString(it) }
        val app = apps.firstOrNull { it.component == wanted } ?: apps.firstOrNull { it.isNavigation }
        return app?.let { VideoSourceChoice.CarApp(it.component, it.label) } ?: VideoSourceChoice.TestPattern
    }

    fun save(context: Context, choice: VideoSourceChoice) {
        val value = when (choice) {
            VideoSourceChoice.TestPattern -> TEST_PATTERN
            is VideoSourceChoice.CarApp -> choice.component.flattenToString()
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SOURCE, value).apply()
    }
}
