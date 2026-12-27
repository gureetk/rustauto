package ca.gureet.rustauto.carhost

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import ca.gureet.rustauto.DriverDisplayChoice
import ca.gureet.rustauto.DriverDisplayOptions
import ca.gureet.rustauto.FrameRateLimit
import ca.gureet.rustauto.VideoTuning
import ca.gureet.rustauto.compositor.PictureSettings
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
 * Each setting has a default for all cars, and a car ([CarProfiles]) may have
 * its own value in its place. Reading takes the `car` to read for, the active
 * one unless said otherwise, and null for the default. Saving writes the
 * default unless a car is named.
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
    private const val KEY_PICTURE = "picture"
    private const val KEY_DRIVER_PICTURE = "driver_picture"
    private const val TEST_PATTERN = "test_pattern"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Calls [listener] on the main thread for every change. Keep a reference to it: Android doesn't. */
    fun addListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).registerOnSharedPreferenceChangeListener(listener)

    fun removeListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)

    /** The name of [key] as [car] has its own value of it. */
    private fun carKey(car: String, key: String) = "car:$car:$key"

    /** The key to read [key] from: [car]'s own if it has one. */
    private fun SharedPreferences.keyFor(key: String, car: String?): String =
        car?.let { carKey(it, key) }?.takeIf { contains(it) } ?: key

    private fun string(context: Context, key: String, car: String?): String? =
        prefs(context).run { getString(keyFor(key, car), null) }

    private fun boolean(context: Context, key: String, car: String?, default: Boolean): Boolean =
        prefs(context).run { getBoolean(keyFor(key, car), default) }

    private fun int(context: Context, key: String, car: String?, default: Int): Int =
        prefs(context).run { getInt(keyFor(key, car), default) }

    private fun write(context: Context, key: String, car: String?, put: SharedPreferences.Editor.(String) -> Unit) {
        val edit = prefs(context).edit()
        edit.put(car?.let { carKey(it, key) } ?: key)
        edit.apply()
    }

    /** How many settings [car] has of its own, not counting what the car screen remembers. */
    fun ownSettings(context: Context, car: String): Int = prefs(context).all.keys.count {
        it.startsWith(carKey(car, "")) && it != carKey(car, KEY_MODE) && it != carKey(car, KEY_MEDIA_APP)
    }

    /** Takes away [car]'s own values, so that it follows the defaults again. */
    fun useDefaults(context: Context, car: String) {
        val prefs = prefs(context)
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith(carKey(car, "")) }.forEach { edit.remove(it) }
        edit.apply()
    }

    /** Whether any car, or a new one, wants the driver display. */
    fun anyDriverDisplay(context: Context): Boolean =
        (CarProfiles.all(context).map { it.id } + null).any { driverDisplay(context, it) != DriverDisplayChoice.OFF }

    /**
     * What the native session needs to know about each car before it connects,
     * as `nativeStartUsb` reads it: whether it wants the wheel keys and the
     * driver display, and how it says who it is.
     */
    fun carOptions(context: Context): String = CarProfiles.all(context).joinToString("\u001e") { car ->
        val keys = if (wheelKeys(context, car.id)) "1" else "0"
        val display = if (driverDisplay(context, car.id) != DriverDisplayChoice.OFF) "1" else "0"
        keys + display + car.identity
    }

    fun load(context: Context, car: String? = CarProfiles.active(context)): VideoSourceChoice {
        val saved = string(context, KEY_SOURCE, car)
        if (saved == TEST_PATTERN && testPatternOffered(context)) return VideoSourceChoice.TestPattern
        val apps = CarApps.installed(context)
        val wanted = saved?.let { ComponentName.unflattenFromString(it) }
        val app = apps.firstOrNull { it.component == wanted } ?: apps.firstOrNull { it.isNavigation }
        return app?.let { VideoSourceChoice.CarApp(it.component, it.label) } ?: VideoSourceChoice.NoMapApp
    }

    /** The test pattern is a debugging tool, so only debug builds have it. */
    fun testPatternOffered(context: Context): Boolean =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    fun save(context: Context, choice: VideoSourceChoice, car: String? = null) {
        val value = when (choice) {
            VideoSourceChoice.TestPattern -> TEST_PATTERN
            // Nothing picked: the first navigation app installed is used.
            VideoSourceChoice.NoMapApp -> null
            is VideoSourceChoice.CarApp -> choice.component.flattenToString()
        }
        write(context, KEY_SOURCE, car) { putString(it, value) }
    }

    /** Where the full-screen mini player goes; on the right unless the user picked otherwise. */
    fun playerPosition(context: Context, car: String? = CarProfiles.active(context)): PlayerPosition =
        enumOrNull<PlayerPosition>(string(context, KEY_PLAYER, car)) ?: PlayerPosition.RIGHT

    fun savePlayerPosition(context: Context, position: PlayerPosition, car: String? = null) {
        write(context, KEY_PLAYER, car) { putString(it, position.name) }
    }

    /** How tall the split-screen music strip is on a portrait screen; standard unless the user picked otherwise. */
    fun portraitPlayerSize(context: Context, car: String? = CarProfiles.active(context)): PortraitPlayerSize =
        enumOrNull<PortraitPlayerSize>(string(context, KEY_PORTRAIT_PLAYER, car)) ?: PortraitPlayerSize.STANDARD

    fun savePortraitPlayerSize(context: Context, size: PortraitPlayerSize, car: String? = null) {
        write(context, KEY_PORTRAIT_PLAYER, car) { putString(it, size.name) }
    }

    /** Day or night on the car screen; automatic (the car's light sensor) unless the user picked otherwise. */
    fun themeChoice(context: Context, car: String? = CarProfiles.active(context)): ThemeChoice =
        enumOrNull<ThemeChoice>(string(context, KEY_THEME, car)) ?: ThemeChoice.AUTOMATIC

    fun saveThemeChoice(context: Context, choice: ThemeChoice, car: String? = null) {
        write(context, KEY_THEME, car) { putString(it, choice.name) }
    }

    /** How opaque the turn card's background is, in percent (100: solid, the map doesn't show through). */
    fun turnCardOpacity(context: Context, car: String? = CarProfiles.active(context)): Int =
        clampOpacity(int(context, KEY_TURN_OPACITY, car, MAX_OPACITY_PERCENT))

    fun saveTurnCardOpacity(context: Context, percent: Int, car: String? = null) {
        write(context, KEY_TURN_OPACITY, car) { putInt(it, clampOpacity(percent)) }
    }

    /** How opaque the split-screen music player's background is, in percent. */
    fun playerOpacity(context: Context, car: String? = CarProfiles.active(context)): Int =
        clampOpacity(int(context, KEY_PLAYER_OPACITY, car, MAX_OPACITY_PERCENT))

    fun savePlayerOpacity(context: Context, percent: Int, car: String? = null) {
        write(context, KEY_PLAYER_OPACITY, car) { putInt(it, clampOpacity(percent)) }
    }

    private fun clampOpacity(percent: Int) = percent.coerceIn(MIN_OPACITY_PERCENT, MAX_OPACITY_PERCENT)

    /** The rail's voice assistant button; off unless the user turns it on. */
    fun voiceButton(context: Context, car: String? = CarProfiles.active(context)): Boolean =
        boolean(context, KEY_VOICE, car, false)

    fun saveVoiceButton(context: Context, on: Boolean, car: String? = null) {
        write(context, KEY_VOICE, car) { putBoolean(it, on) }
    }

    /**
     * Whether the car's steering wheel media, call and voice keys come to
     * rustauto (on) or stay with the car (off, where media keys go over
     * Bluetooth). Read when the car connects.
     */
    fun wheelKeys(context: Context, car: String? = CarProfiles.active(context)): Boolean =
        boolean(context, KEY_WHEEL_KEYS, car, true)

    fun saveWheelKeys(context: Context, on: Boolean, car: String? = null) {
        write(context, KEY_WHEEL_KEYS, car) { putBoolean(it, on) }
    }

    /**
     * Whether music, messages, the phone and the app launcher fill the screen
     * (on) or float over the map (off). Read when the car connects.
     */
    fun fullScreenApps(context: Context, car: String? = CarProfiles.active(context)): Boolean =
        boolean(context, KEY_FULL_SCREEN_APPS, car, false)

    fun saveFullScreenApps(context: Context, on: Boolean, car: String? = null) {
        write(context, KEY_FULL_SCREEN_APPS, car) { putBoolean(it, on) }
    }

    /** Where on the main screen the picture goes and how big it is drawn. Applies at once. */
    fun picture(context: Context, car: String? = CarProfiles.active(context)): PictureSettings =
        PictureSettings.decode(string(context, KEY_PICTURE, car))

    fun savePicture(context: Context, picture: PictureSettings, car: String? = null) {
        write(context, KEY_PICTURE, car) { putString(it, picture.within().encode()) }
    }

    /** [picture], for the driver display. */
    fun driverPicture(context: Context, car: String? = CarProfiles.active(context)): PictureSettings =
        PictureSettings.decode(string(context, KEY_DRIVER_PICTURE, car))

    fun saveDriverPicture(context: Context, picture: PictureSettings, car: String? = null) {
        write(context, KEY_DRIVER_PICTURE, car) { putString(it, picture.within().encode()) }
    }

    /** Debugging: how to read the car's touch coordinates. Read on every touch, so it applies at once. */
    fun touchMode(context: Context, car: String? = CarProfiles.active(context)): TouchMode =
        enumOrNull<TouchMode>(string(context, KEY_TOUCH_MODE, car)) ?: TouchMode.AUTO

    fun saveTouchMode(context: Context, mode: TouchMode, car: String? = null) {
        write(context, KEY_TOUCH_MODE, car) { putString(it, mode.name) }
    }

    /** Debugging: mark where each touch lands on the car screen. Read when the car connects. */
    fun showTouches(context: Context, car: String? = CarProfiles.active(context)): Boolean =
        boolean(context, KEY_SHOW_TOUCHES, car, false)

    fun saveShowTouches(context: Context, on: Boolean, car: String? = null) {
        write(context, KEY_SHOW_TOUCHES, car) { putBoolean(it, on) }
    }

    /**
     * Debugging: the most frames a second to send, and whether to leave out
     * unchanged ones. Read for every frame, so a change applies at once.
     */
    fun videoTuning(context: Context, car: String? = CarProfiles.active(context)): VideoTuning {
        val default = VideoTuning()
        return VideoTuning(
            limit = enumOrNull<FrameRateLimit>(string(context, KEY_FRAME_RATE, car)) ?: default.limit,
            skipUnchanged = boolean(context, KEY_SKIP_UNCHANGED, car, default.skipUnchanged),
        )
    }

    fun saveFrameRateLimit(context: Context, limit: FrameRateLimit, car: String? = null) {
        write(context, KEY_FRAME_RATE, car) { putString(it, limit.name) }
    }

    fun saveSkipUnchanged(context: Context, on: Boolean, car: String? = null) {
        write(context, KEY_SKIP_UNCHANGED, car) { putBoolean(it, on) }
    }

    /**
     * Debugging: what goes on the screen behind the steering wheel. Whether
     * the car is asked for that screen at all is read when it connects;
     * another picture on it applies at once.
     */
    fun driverDisplay(context: Context, car: String? = CarProfiles.active(context)): DriverDisplayChoice =
        enumOrNull<DriverDisplayChoice>(string(context, KEY_DRIVER_DISPLAY, car)) ?: DriverDisplayChoice.OFF

    fun saveDriverDisplay(context: Context, choice: DriverDisplayChoice, car: String? = null) {
        write(context, KEY_DRIVER_DISPLAY, car) { putString(it, choice.name) }
    }

    /**
     * Debugging: the next turn, the time and distance left and the arrival over
     * the app's own map on the driver display. Off until a test shows what the car adds by itself.
     * Applies at once.
     */
    fun driverDisplayTripPill(context: Context, car: String? = CarProfiles.active(context)): Boolean =
        boolean(context, KEY_DRIVER_TRIP_PILL, car, false)

    fun saveDriverDisplayTripPill(context: Context, on: Boolean, car: String? = null) {
        write(context, KEY_DRIVER_TRIP_PILL, car) { putBoolean(it, on) }
    }

    fun driverDisplayOptions(context: Context, car: String? = CarProfiles.active(context)) = DriverDisplayOptions(
        driverDisplay(context, car),
        driverDisplayTripPill(context, car),
        driverPicture(context, car),
    )

    /**
     * Debugging: tell the car that rustauto navigates, while [driverDisplay]
     * is in use. Applies at once.
     */
    fun claimNavigation(context: Context, car: String? = CarProfiles.active(context)): Boolean =
        boolean(context, KEY_CLAIM_NAVIGATION, car, false)

    fun saveClaimNavigation(context: Context, on: Boolean, car: String? = null) {
        write(context, KEY_CLAIM_NAVIGATION, car) { putBoolean(it, on) }
    }

    /** Debugging: the rail's Restart picture button. Read when the car connects. */
    fun restartButton(context: Context, car: String? = CarProfiles.active(context)): Boolean =
        boolean(context, KEY_RESTART_BUTTON, car, true)

    fun saveRestartButton(context: Context, on: Boolean, car: String? = null) {
        write(context, KEY_RESTART_BUTTON, car) { putBoolean(it, on) }
    }

    /**
     * Whether to ask a car that switched to its own screen for a call to show
     * rustauto again once the call is over. Read each time, so it applies at once.
     */
    fun returnAfterCall(context: Context, car: String? = CarProfiles.active(context)): Boolean =
        boolean(context, KEY_RETURN_AFTER_CALL, car, true)

    fun saveReturnAfterCall(context: Context, on: Boolean, car: String? = null) {
        write(context, KEY_RETURN_AFTER_CALL, car) { putBoolean(it, on) }
    }

    /** Split or full screen, as the driver last left it on the car screen. */
    fun dashboardMode(context: Context, car: String? = CarProfiles.active(context)): DashboardMode =
        enumOrNull<DashboardMode>(string(context, KEY_MODE, car)) ?: DashboardMode.SPLIT

    fun saveDashboardMode(context: Context, mode: DashboardMode, car: String? = null) {
        write(context, KEY_MODE, car) { putString(it, mode.name) }
    }

    /** The package of the media app last shown full screen on the car, if any. */
    fun mediaApp(context: Context, car: String? = CarProfiles.active(context)): String? =
        string(context, KEY_MEDIA_APP, car)

    fun saveMediaApp(context: Context, packageName: String, car: String? = null) {
        write(context, KEY_MEDIA_APP, car) { putString(it, packageName) }
    }

    private inline fun <reified T : Enum<T>> enumOrNull(name: String?): T? =
        enumValues<T>().firstOrNull { it.name == name }
}
