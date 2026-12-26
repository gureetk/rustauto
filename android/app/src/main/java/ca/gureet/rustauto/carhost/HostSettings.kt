package ca.gureet.rustauto.carhost

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import ca.gureet.rustauto.DriverDisplayChoice
import ca.gureet.rustauto.DriverDisplayOptions
import ca.gureet.rustauto.FrameRateLimit
import ca.gureet.rustauto.VideoTuning
import ca.gureet.rustauto.dashboard.DashboardMode
import ca.gureet.rustauto.dashboard.PlayerPosition
import ca.gureet.rustauto.dashboard.PortraitPlayerSize
import ca.gureet.rustauto.dashboard.TouchMode
import ca.gureet.rustauto.theme.ThemeChoice

/** What the car screen shows during a session. */
sealed interface VideoSourceChoice {
    /** The Milestone 1 colour-bar test pattern, in debug builds; no car app. */
    data object TestPattern : VideoSourceChoice

    /** No navigation app is installed: the usual screen, with a note where the map goes. */
    data object NoMapApp : VideoSourceChoice

    /** A car app's own surface (its map, for a navigation app). */
    data class CarApp(val component: ComponentName, val label: String) : VideoSourceChoice
}

/**
 * The car screen's settings, kept in shared preferences: the navigation app,
 * where the full-screen mini player goes, how big the music strip is on a
 * portrait screen, day or night, whether the map was last full screen, and
 * the media app last opened full screen.
 *
 * With no navigation app saved, the first installed one is used (Vela Maps if
 * it's there), and [VideoSourceChoice.NoMapApp] if there are none.
 */
object HostSettings {
    private const val PREFS = "host_settings"
    private const val KEY_SOURCE = "video_source"
    private const val KEY_PLAYER = "player_position"
    private const val KEY_MODE = "dashboard_mode"
    private const val KEY_PORTRAIT_PLAYER = "portrait_player_size"
    private const val KEY_MEDIA_APP = "media_app"
    private const val KEY_THEME = "car_theme"
    private const val KEY_TURN_OPACITY = "turn_card_opacity"
    private const val KEY_PLAYER_OPACITY = "player_opacity"
    const val MIN_OPACITY_PERCENT = 30
    const val MAX_OPACITY_PERCENT = 100
    private const val KEY_VOICE = "voice_button"
    private const val KEY_WHEEL_KEYS = "wheel_keys"
    private const val KEY_FULL_SCREEN_APPS = "full_screen_apps"
    private const val KEY_TOUCH_MODE = "touch_mode"
    private const val KEY_SHOW_TOUCHES = "show_touches"
    private const val KEY_FRAME_RATE = "frame_rate_limit"
    private const val KEY_SKIP_UNCHANGED = "skip_unchanged_frames"
    private const val KEY_RESTART_BUTTON = "restart_picture_button"
    private const val KEY_RETURN_AFTER_CALL = "return_after_call"
    private const val KEY_DRIVER_DISPLAY = "driver_display_choice"
    private const val KEY_DRIVER_TRIP_PILL = "driver_display_trip_pill"
    private const val KEY_CLAIM_NAVIGATION = "claim_navigation"
    private const val TEST_PATTERN = "test_pattern"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Calls [listener] on the main thread for every change. Keep a reference to it: Android doesn't. */
    fun addListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).registerOnSharedPreferenceChangeListener(listener)

    fun removeListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)

    fun load(context: Context): VideoSourceChoice {
        val saved = prefs(context).getString(KEY_SOURCE, null)
        if (saved == TEST_PATTERN && testPatternOffered(context)) return VideoSourceChoice.TestPattern
        val apps = CarApps.installed(context)
        val wanted = saved?.let { ComponentName.unflattenFromString(it) }
        val app = apps.firstOrNull { it.component == wanted } ?: apps.firstOrNull { it.isNavigation }
        return app?.let { VideoSourceChoice.CarApp(it.component, it.label) } ?: VideoSourceChoice.NoMapApp
    }

    /** The test pattern is a debugging tool, so only debug builds have it. */
    fun testPatternOffered(context: Context): Boolean =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    fun save(context: Context, choice: VideoSourceChoice) {
        val value = when (choice) {
            VideoSourceChoice.TestPattern -> TEST_PATTERN
            // Nothing picked: the first navigation app installed is used.
            VideoSourceChoice.NoMapApp -> null
            is VideoSourceChoice.CarApp -> choice.component.flattenToString()
        }
        prefs(context).edit().putString(KEY_SOURCE, value).apply()
    }

    /** Where the full-screen mini player goes; on the right unless the user picked otherwise. */
    fun playerPosition(context: Context): PlayerPosition =
        enumOrNull<PlayerPosition>(prefs(context).getString(KEY_PLAYER, null)) ?: PlayerPosition.RIGHT

    fun savePlayerPosition(context: Context, position: PlayerPosition) {
        prefs(context).edit().putString(KEY_PLAYER, position.name).apply()
    }

    /** How tall the split-screen music strip is on a portrait screen; standard unless the user picked otherwise. */
    fun portraitPlayerSize(context: Context): PortraitPlayerSize =
        enumOrNull<PortraitPlayerSize>(prefs(context).getString(KEY_PORTRAIT_PLAYER, null))
            ?: PortraitPlayerSize.STANDARD

    fun savePortraitPlayerSize(context: Context, size: PortraitPlayerSize) {
        prefs(context).edit().putString(KEY_PORTRAIT_PLAYER, size.name).apply()
    }

    /** Day or night on the car screen; automatic (the car's light sensor) unless the user picked otherwise. */
    fun themeChoice(context: Context): ThemeChoice =
        enumOrNull<ThemeChoice>(prefs(context).getString(KEY_THEME, null)) ?: ThemeChoice.AUTOMATIC

    fun saveThemeChoice(context: Context, choice: ThemeChoice) {
        prefs(context).edit().putString(KEY_THEME, choice.name).apply()
    }

    /** How opaque the turn card's background is, in percent (100: solid, the map doesn't show through). */
    fun turnCardOpacity(context: Context): Int =
        clampOpacity(prefs(context).getInt(KEY_TURN_OPACITY, MAX_OPACITY_PERCENT))

    fun saveTurnCardOpacity(context: Context, percent: Int) {
        prefs(context).edit().putInt(KEY_TURN_OPACITY, clampOpacity(percent)).apply()
    }

    /** How opaque the split-screen music player's background is, in percent. */
    fun playerOpacity(context: Context): Int =
        clampOpacity(prefs(context).getInt(KEY_PLAYER_OPACITY, MAX_OPACITY_PERCENT))

    fun savePlayerOpacity(context: Context, percent: Int) {
        prefs(context).edit().putInt(KEY_PLAYER_OPACITY, clampOpacity(percent)).apply()
    }

    private fun clampOpacity(percent: Int) = percent.coerceIn(MIN_OPACITY_PERCENT, MAX_OPACITY_PERCENT)

    /** The rail's voice assistant button; off unless the user turns it on. */
    fun voiceButton(context: Context): Boolean = prefs(context).getBoolean(KEY_VOICE, false)

    fun saveVoiceButton(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOICE, on).apply()
    }

    /**
     * Whether the car's steering wheel media, call and voice keys come to
     * rustauto (on) or stay with the car (off, where media keys go over
     * Bluetooth). Read when the car connects.
     */
    fun wheelKeys(context: Context): Boolean = prefs(context).getBoolean(KEY_WHEEL_KEYS, true)

    fun saveWheelKeys(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_WHEEL_KEYS, on).apply()
    }

    /**
     * Whether music, messages, the phone and the app launcher fill the screen
     * (on) or float over the map (off). Read when the car connects.
     */
    fun fullScreenApps(context: Context): Boolean = prefs(context).getBoolean(KEY_FULL_SCREEN_APPS, false)

    fun saveFullScreenApps(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_FULL_SCREEN_APPS, on).apply()
    }

    /** Debugging: how to read the car's touch coordinates. Read on every touch, so it applies at once. */
    fun touchMode(context: Context): TouchMode =
        enumOrNull<TouchMode>(prefs(context).getString(KEY_TOUCH_MODE, null)) ?: TouchMode.AUTO

    fun saveTouchMode(context: Context, mode: TouchMode) {
        prefs(context).edit().putString(KEY_TOUCH_MODE, mode.name).apply()
    }

    /** Debugging: mark where each touch lands on the car screen. Read when the car connects. */
    fun showTouches(context: Context): Boolean = prefs(context).getBoolean(KEY_SHOW_TOUCHES, false)

    fun saveShowTouches(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_TOUCHES, on).apply()
    }

    /**
     * Debugging: the most frames a second to send, and whether to leave out
     * unchanged ones. Read for every frame, so a change applies at once.
     */
    fun videoTuning(context: Context): VideoTuning {
        val prefs = prefs(context)
        val default = VideoTuning()
        return VideoTuning(
            limit = enumOrNull<FrameRateLimit>(prefs.getString(KEY_FRAME_RATE, null)) ?: default.limit,
            skipUnchanged = prefs.getBoolean(KEY_SKIP_UNCHANGED, default.skipUnchanged),
        )
    }

    fun saveFrameRateLimit(context: Context, limit: FrameRateLimit) {
        prefs(context).edit().putString(KEY_FRAME_RATE, limit.name).apply()
    }

    fun saveSkipUnchanged(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_SKIP_UNCHANGED, on).apply()
    }

    /**
     * Debugging: what goes on the screen behind the steering wheel. Whether
     * the car is asked for that screen at all is read when it connects;
     * another picture on it applies at once.
     */
    fun driverDisplay(context: Context): DriverDisplayChoice =
        enumOrNull<DriverDisplayChoice>(prefs(context).getString(KEY_DRIVER_DISPLAY, null)) ?: DriverDisplayChoice.OFF

    fun saveDriverDisplay(context: Context, choice: DriverDisplayChoice) {
        prefs(context).edit().putString(KEY_DRIVER_DISPLAY, choice.name).apply()
    }

    /**
     * Debugging: the next turn, the time and distance left and the arrival over
     * the app's own map on the driver display. Off until a test shows what the car adds by itself.
     * Applies at once.
     */
    fun driverDisplayTripPill(context: Context): Boolean = prefs(context).getBoolean(KEY_DRIVER_TRIP_PILL, false)

    fun saveDriverDisplayTripPill(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_DRIVER_TRIP_PILL, on).apply()
    }

    fun driverDisplayOptions(context: Context) =
        DriverDisplayOptions(driverDisplay(context), driverDisplayTripPill(context))

    /**
     * Debugging: tell the car that rustauto navigates, while [driverDisplay]
     * is in use. Applies at once.
     */
    fun claimNavigation(context: Context): Boolean = prefs(context).getBoolean(KEY_CLAIM_NAVIGATION, false)

    fun saveClaimNavigation(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLAIM_NAVIGATION, on).apply()
    }

    /** Debugging: the rail's Restart picture button. Read when the car connects. */
    fun restartButton(context: Context): Boolean = prefs(context).getBoolean(KEY_RESTART_BUTTON, true)

    fun saveRestartButton(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_RESTART_BUTTON, on).apply()
    }

    /**
     * Whether to ask a car that switched to its own screen for a call to show
     * rustauto again once the call is over. Read each time, so it applies at once.
     */
    fun returnAfterCall(context: Context): Boolean = prefs(context).getBoolean(KEY_RETURN_AFTER_CALL, true)

    fun saveReturnAfterCall(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_RETURN_AFTER_CALL, on).apply()
    }

    /** Split or full screen, as the driver last left it on the car screen. */
    fun dashboardMode(context: Context): DashboardMode =
        enumOrNull<DashboardMode>(prefs(context).getString(KEY_MODE, null)) ?: DashboardMode.SPLIT

    fun saveDashboardMode(context: Context, mode: DashboardMode) {
        prefs(context).edit().putString(KEY_MODE, mode.name).apply()
    }

    /** The package of the media app last shown full screen on the car, if any. */
    fun mediaApp(context: Context): String? = prefs(context).getString(KEY_MEDIA_APP, null)

    fun saveMediaApp(context: Context, packageName: String) {
        prefs(context).edit().putString(KEY_MEDIA_APP, packageName).apply()
    }

    private inline fun <reified T : Enum<T>> enumOrNull(name: String?): T? =
        enumValues<T>().firstOrNull { it.name == name }
}
