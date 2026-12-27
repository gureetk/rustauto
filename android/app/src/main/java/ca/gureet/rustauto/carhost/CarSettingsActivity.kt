package ca.gureet.rustauto.carhost

import android.content.Context
import android.content.Intent
import android.text.InputFilter
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import ca.gureet.rustauto.DriverDisplayChoice
import ca.gureet.rustauto.DriverDisplayState
import ca.gureet.rustauto.FrameRateLimit
import ca.gureet.rustauto.R
import ca.gureet.rustauto.SessionStatus
import ca.gureet.rustauto.SessionStatusStore
import ca.gureet.rustauto.compositor.PictureSettings
import ca.gureet.rustauto.dashboard.PlayerPosition
import ca.gureet.rustauto.dashboard.PortraitPlayerSize
import ca.gureet.rustauto.dashboard.TouchMode
import ca.gureet.rustauto.theme.ThemeChoice
import ca.gureet.rustauto.ui.Page
import ca.gureet.rustauto.ui.PicturePreview

/**
 * The car screen's settings: for one car, or (with no car) the defaults that
 * every car without its own value follows. The first page lists the others:
 * what's shown, how it looks, where it goes, the buttons, and what's only for
 * a car that misbehaves.
 */
class CarSettingsActivity : Page() {
    private enum class Section { CAR, MAP, APPEARANCE, LAYOUT, PICTURE, CONTROLS, DRIVER, VIDEO }

    /** The car the settings are for; null for the defaults. */
    private val car: String? by lazy { intent.getStringExtra(EXTRA_CAR) }
    private val section: Section by lazy {
        Section.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_SECTION) } ?: Section.CAR
    }

    /** What the driver display is doing, shown on its page. */
    private var driverState = DriverDisplayState.OFF
    private val statusListener: (SessionStatus) -> Unit = { status ->
        if (section == Section.DRIVER && status.driverDisplay != driverState) {
            driverState = status.driverDisplay
            refresh()
        }
    }

    override fun onStart() {
        super.onStart()
        SessionStatusStore.addListener(statusListener)
    }

    override fun onStop() {
        SessionStatusStore.removeListener(statusListener)
        super.onStop()
    }

    override fun build(column: LinearLayout) = with(column) {
        when (section) {
            Section.CAR -> carPage()
            Section.MAP -> mapPage()
            Section.APPEARANCE -> appearancePage()
            Section.LAYOUT -> layoutPage()
            Section.PICTURE -> picturePage()
            Section.CONTROLS -> controlsPage()
            Section.DRIVER -> driverPage()
            Section.VIDEO -> videoPage()
        }
    }

    private fun open(section: Section) = startActivity(intent(this, car, section.name))

    private fun LinearLayout.carPage() {
        val context = this@CarSettingsActivity
        val profile = car?.let { CarProfiles.get(context, it) }
        if (car != null && profile == null) {
            // Forgotten.
            finish()
            return
        }
        title(profile?.name ?: getString(R.string.cars_defaults))
        note(
            if (profile == null) {
                getString(R.string.cars_defaults_hint)
            } else {
                getString(R.string.car_hint)
            },
        )
        group(R.string.section_display) {
            link(R.drawable.ic_ra_map, getString(R.string.page_map), mapName()) { open(Section.MAP) }
            link(R.drawable.ic_ra_theme, getString(R.string.page_appearance), themeName(HostSettings.themeChoice(context, car))) {
                open(Section.APPEARANCE)
            }
            link(R.drawable.ic_ra_layout, getString(R.string.page_layout), getString(R.string.page_layout_summary)) {
                open(Section.LAYOUT)
            }
            link(R.drawable.ic_ra_picture, getString(R.string.page_picture), pictureSummary(HostSettings.picture(context, car))) {
                open(Section.PICTURE)
            }
        }
        group(R.string.section_controls) {
            link(R.drawable.ic_ra_buttons, getString(R.string.page_controls), getString(R.string.page_controls_summary)) {
                open(Section.CONTROLS)
            }
        }
        group(R.string.section_advanced) {
            link(R.drawable.ic_ra_gauge, getString(R.string.driver_display_heading), driverName(HostSettings.driverDisplay(context, car))) {
                open(Section.DRIVER)
            }
            link(R.drawable.ic_ra_video, getString(R.string.page_video), getString(R.string.page_video_summary)) {
                open(Section.VIDEO)
            }
        }
        if (profile == null) return
        val own = HostSettings.ownSettings(context, profile.id)
        group(R.string.section_this_car) {
            action(null, getString(R.string.car_rename), profile.name) { rename(profile) }
            action(
                null,
                getString(R.string.car_use_defaults),
                if (own == 0) {
                    getString(R.string.car_follows_defaults)
                } else {
                    resources.getQuantityString(R.plurals.car_own_settings, own, own)
                },
            ) {
                confirm(R.string.car_use_defaults_question) {
                    HostSettings.useDefaults(context, profile.id)
                    refresh()
                }
            }
            action(null, getString(R.string.car_forget)) {
                confirm(R.string.car_forget_question) {
                    CarProfiles.forget(context, profile.id)
                    finish()
                }
            }
        }
    }

    private fun mapName(): String = when (val choice = HostSettings.load(this, car)) {
        VideoSourceChoice.TestPattern -> getString(R.string.host_settings_test_pattern)
        VideoSourceChoice.NoMapApp -> getString(R.string.no_map_app)
        is VideoSourceChoice.CarApp -> choice.label
    }

    private fun LinearLayout.mapPage() {
        val context = this@CarSettingsActivity
        title(getString(R.string.page_map))
        note(R.string.host_settings_nav_hint)
        val current = HostSettings.load(context, car)
        val apps = CarApps.installed(context)
        if (apps.none { it.isNavigation }) note(R.string.host_settings_no_apps)
        group {
            for (app in apps) {
                val choice = VideoSourceChoice.CarApp(app.component, app.label)
                choice(
                    app.label,
                    if (app.isNavigation) null else getString(R.string.host_settings_not_navigation),
                    selected = choice == current,
                    enabled = app.isNavigation,
                ) { HostSettings.save(context, choice, car) }
            }
            if (HostSettings.testPatternOffered(context)) {
                choice(
                    getString(R.string.host_settings_test_pattern),
                    getString(R.string.host_settings_test_pattern_hint),
                    selected = current == VideoSourceChoice.TestPattern,
                ) { HostSettings.save(context, VideoSourceChoice.TestPattern, car) }
            }
        }
        note(R.string.applies_next_connection)
    }

    private fun themeName(choice: ThemeChoice): String = getString(
        when (choice) {
            ThemeChoice.AUTOMATIC -> R.string.theme_automatic
            ThemeChoice.LIGHT -> R.string.theme_light
            ThemeChoice.DARK -> R.string.theme_dark
        },
    )

    private fun LinearLayout.appearancePage() {
        val context = this@CarSettingsActivity
        title(getString(R.string.page_appearance))
        group(R.string.theme_heading) {
            val current = HostSettings.themeChoice(context, car)
            for (choice in listOf(ThemeChoice.AUTOMATIC, ThemeChoice.LIGHT, ThemeChoice.DARK)) {
                val summary = if (choice == ThemeChoice.AUTOMATIC) getString(R.string.theme_automatic_hint) else null
                choice(themeName(choice), summary, selected = choice == current) {
                    HostSettings.saveThemeChoice(context, choice, car)
                }
            }
        }
        group(R.string.see_through_heading) {
            val min = HostSettings.MIN_OPACITY_PERCENT
            val max = HostSettings.MAX_OPACITY_PERCENT
            slider(
                HostSettings.turnCardOpacity(context, car), min, max, OPACITY_STEP,
                label = { getString(R.string.turn_card_opacity, it) },
            ) { HostSettings.saveTurnCardOpacity(context, it, car) }
            slider(
                HostSettings.playerOpacity(context, car), min, max, OPACITY_STEP,
                label = { getString(R.string.player_opacity, it) },
            ) { HostSettings.savePlayerOpacity(context, it, car) }
        }
        note(R.string.see_through_hint)
        note(R.string.applies_next_connection)
    }

    private fun LinearLayout.layoutPage() {
        val context = this@CarSettingsActivity
        title(getString(R.string.page_layout))
        group {
            toggle(
                getString(R.string.host_settings_full_screen_apps),
                getString(R.string.host_settings_full_screen_hint),
                HostSettings.fullScreenApps(context, car),
            ) { HostSettings.saveFullScreenApps(context, it, car) }
        }
        group(R.string.host_settings_player_heading) {
            val current = HostSettings.playerPosition(context, car)
            val positions = listOf(
                PlayerPosition.RIGHT to R.string.host_settings_player_right,
                PlayerPosition.LEFT to R.string.host_settings_player_left,
                PlayerPosition.HIDDEN to R.string.host_settings_player_hidden,
            )
            for ((position, label) in positions) {
                choice(getString(label), selected = position == current) {
                    HostSettings.savePlayerPosition(context, position, car)
                }
            }
        }
        note(R.string.host_settings_player_hint)
        group(R.string.host_settings_portrait_heading) {
            val current = HostSettings.portraitPlayerSize(context, car)
            val sizes = listOf(
                Triple(PortraitPlayerSize.LARGE, R.string.portrait_large, R.string.portrait_large_hint),
                Triple(PortraitPlayerSize.STANDARD, R.string.portrait_standard, R.string.portrait_standard_hint),
                Triple(PortraitPlayerSize.COMPACT, R.string.portrait_compact, R.string.portrait_compact_hint),
            )
            for ((size, label, summary) in sizes) {
                choice(getString(label), getString(summary), selected = size == current) {
                    HostSettings.savePortraitPlayerSize(context, size, car)
                }
            }
        }
        note(R.string.applies_next_connection)
    }

    private fun pictureSummary(picture: PictureSettings): String = if (picture == PictureSettings()) {
        getString(R.string.picture_whole_screen)
    } else {
        getString(
            R.string.picture_summary,
            100 - picture.left - picture.right,
            100 - picture.top - picture.bottom,
            picture.scale,
        )
    }

    private fun LinearLayout.picturePage() {
        val context = this@CarSettingsActivity
        title(getString(R.string.page_picture))
        note(R.string.picture_hint)
        val profile = car?.let { CarProfiles.get(context, it) }
        pictureControls(
            profile?.screenWidth?.takeIf { it > 0 } ?: PREVIEW_WIDTH,
            profile?.screenHeight?.takeIf { it > 0 } ?: PREVIEW_HEIGHT,
            HostSettings.picture(context, car),
            sizeSlider = true,
        ) { HostSettings.savePicture(context, it, car) }
    }

    /** A drawing of the screen, a slider for each edge, and one for the size of things if [sizeSlider]. */
    private fun LinearLayout.pictureControls(
        width: Int,
        height: Int,
        current: PictureSettings,
        sizeSlider: Boolean,
        save: (PictureSettings) -> Unit,
    ) {
        var settings = current
        val preview = PicturePreview(this@CarSettingsActivity, width, height, settings).apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        group { custom(preview) }
        fun set(next: PictureSettings, keep: Boolean) {
            settings = next.within()
            preview.settings = settings
            if (keep) {
                save(settings)
                // The other side's room may have shrunk. Later, as the slider is still busy.
                window.decorView.post { refresh() }
            }
        }
        group(R.string.picture_edges_heading) {
            fun edge(label: Int, value: Int, change: (Int) -> PictureSettings) = slider(
                value, 0, PictureSettings.MAX_EDGE, 1,
                label = { getString(label, it) },
                onMoved = { set(change(it), keep = false) },
            ) { set(change(it), keep = true) }
            edge(R.string.picture_left, current.left) { settings.copy(left = it) }
            edge(R.string.picture_right, current.right) { settings.copy(right = it) }
            edge(R.string.picture_top, current.top) { settings.copy(top = it) }
            edge(R.string.picture_bottom, current.bottom) { settings.copy(bottom = it) }
        }
        if (sizeSlider) {
            group(R.string.picture_size_heading) {
                slider(
                    current.scale, PictureSettings.MIN_SCALE, PictureSettings.MAX_SCALE, SCALE_STEP,
                    label = { getString(R.string.picture_scale, it) },
                ) { set(settings.copy(scale = it), keep = true) }
            }
        }
        group {
            action(null, getString(R.string.picture_reset)) {
                save(PictureSettings())
                refresh()
            }
        }
    }

    private fun LinearLayout.controlsPage() {
        val context = this@CarSettingsActivity
        title(getString(R.string.page_controls))
        group(R.string.host_settings_wheel_heading) {
            toggle(
                getString(R.string.host_settings_wheel_keys),
                getString(R.string.host_settings_wheel_hint),
                HostSettings.wheelKeys(context, car),
            ) { HostSettings.saveWheelKeys(context, it, car) }
        }
        group(R.string.controls_screen_heading) {
            val available = VoiceAssistant.available(context)
            toggle(
                getString(R.string.host_settings_voice_button),
                getString(if (available) R.string.host_settings_voice_hint else R.string.host_settings_voice_unavailable),
                available && HostSettings.voiceButton(context, car),
                enabled = available,
            ) { HostSettings.saveVoiceButton(context, it, car) }
            toggle(
                getString(R.string.restart_picture),
                getString(R.string.host_settings_video_restart_button),
                HostSettings.restartButton(context, car),
            ) { HostSettings.saveRestartButton(context, it, car) }
        }
        group(R.string.controls_calls_heading) {
            toggle(
                getString(R.string.host_settings_phone_return),
                getString(R.string.host_settings_phone_return_hint),
                HostSettings.returnAfterCall(context, car),
            ) { HostSettings.saveReturnAfterCall(context, it, car) }
        }
        note(R.string.applies_next_connection_but_calls)
    }

    private fun driverName(choice: DriverDisplayChoice): String = getString(
        when (choice) {
            DriverDisplayChoice.OFF -> R.string.driver_display_choice_off
            DriverDisplayChoice.TEST_PICTURE -> R.string.driver_display_choice_picture
            DriverDisplayChoice.MAP -> R.string.driver_display_choice_map
            DriverDisplayChoice.APP_MAP -> R.string.driver_display_choice_app_map
        },
    )

    private fun LinearLayout.driverPage() {
        val context = this@CarSettingsActivity
        title(getString(R.string.driver_display_heading))
        note(R.string.driver_display_hint)
        note(
            getString(
                when (driverState) {
                    DriverDisplayState.OFF -> R.string.driver_display_off
                    DriverDisplayState.WAITING -> R.string.driver_display_waiting
                    DriverDisplayState.SHOWING -> R.string.driver_display_showing
                    DriverDisplayState.HIDDEN -> R.string.driver_display_hidden
                    DriverDisplayState.UNAVAILABLE -> R.string.driver_display_unavailable
                },
            ),
        )
        val current = HostSettings.driverDisplay(context, car)
        group {
            for (choice in DriverDisplayChoice.entries) {
                val summary = if (choice == DriverDisplayChoice.APP_MAP) {
                    getString(R.string.driver_display_app_map_hint)
                } else {
                    null
                }
                choice(driverName(choice), summary, selected = choice == current) {
                    HostSettings.saveDriverDisplay(context, choice, car)
                }
            }
        }
        if (current == DriverDisplayChoice.OFF) return
        group {
            toggle(
                getString(R.string.driver_display_trip_pill),
                getString(R.string.driver_display_trip_pill_hint),
                HostSettings.driverDisplayTripPill(context, car),
            ) { HostSettings.saveDriverDisplayTripPill(context, it, car) }
            toggle(
                getString(R.string.driver_display_claim),
                getString(R.string.driver_display_claim_hint),
                HostSettings.claimNavigation(context, car),
            ) { HostSettings.saveClaimNavigation(context, it, car) }
        }
        val profile = car?.let { CarProfiles.get(context, it) }
        note(R.string.driver_picture_hint)
        pictureControls(
            profile?.driverWidth?.takeIf { it > 0 } ?: PREVIEW_WIDTH,
            profile?.driverHeight?.takeIf { it > 0 } ?: PREVIEW_HEIGHT,
            HostSettings.driverPicture(context, car),
            sizeSlider = false,
        ) { HostSettings.saveDriverPicture(context, it, car) }
    }

    private fun LinearLayout.videoPage() {
        val context = this@CarSettingsActivity
        title(getString(R.string.page_video))
        note(R.string.debug_settings_hint)
        val tuning = HostSettings.videoTuning(context, car)
        group(R.string.host_settings_video_rate) {
            val rates = listOf(
                Triple(FrameRateLimit.FPS_24, R.string.video_24, R.string.video_24_hint),
                Triple(FrameRateLimit.FPS_30, R.string.video_30, R.string.video_30_hint),
                Triple(FrameRateLimit.FPS_60, R.string.video_60, R.string.video_60_hint),
            )
            for ((limit, label, summary) in rates) {
                choice(getString(label), getString(summary), selected = limit == tuning.limit) {
                    HostSettings.saveFrameRateLimit(context, limit, car)
                }
            }
        }
        group {
            toggle(
                getString(R.string.host_settings_video_skip),
                getString(R.string.host_settings_video_skip_hint),
                tuning.skipUnchanged,
            ) { HostSettings.saveSkipUnchanged(context, it, car) }
        }
        note(R.string.host_settings_video_hint)
        val touch = HostSettings.touchMode(context, car)
        group(R.string.host_settings_touch_heading) {
            val modes = listOf(
                Triple(TouchMode.AUTO, R.string.touch_auto, R.string.touch_auto_hint),
                Triple(TouchMode.SHOWN, R.string.touch_shown, R.string.touch_shown_hint),
                Triple(TouchMode.FRAME, R.string.touch_frame, R.string.touch_frame_hint),
                Triple(TouchMode.PIXELS, R.string.touch_pixels, R.string.touch_pixels_hint),
            )
            for ((mode, label, summary) in modes) {
                choice(getString(label), getString(summary), selected = mode == touch) {
                    HostSettings.saveTouchMode(context, mode, car)
                }
            }
        }
        note(R.string.host_settings_touch_hint)
        group {
            toggle(
                getString(R.string.host_settings_show_touches),
                getString(R.string.host_settings_show_touches_hint),
                HostSettings.showTouches(context, car),
            ) { HostSettings.saveShowTouches(context, it, car) }
        }
    }

    private fun rename(profile: CarProfile) {
        val field = EditText(this).apply {
            setText(profile.name)
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            filters = arrayOf<InputFilter>(InputFilter.LengthFilter(MAX_NAME_LENGTH))
            setSingleLine()
        }
        val frame = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.car_rename)
            .setView(frame)
            .setPositiveButton(R.string.save) { _, _ ->
                CarProfiles.rename(this, profile.id, field.text.toString())
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirm(question: Int, then: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(question)
            .setPositiveButton(android.R.string.ok) { _, _ -> then() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    companion object {
        private const val EXTRA_CAR = "car"
        private const val EXTRA_SECTION = "section"
        private const val OPACITY_STEP = 5
        private const val SCALE_STEP = 5
        private const val MAX_NAME_LENGTH = 40

        /** A screen to draw before the car's size is known. */
        private const val PREVIEW_WIDTH = 1280
        private const val PREVIEW_HEIGHT = 720

        /** Opens the settings of [car], or the defaults with null. */
        fun intent(context: Context, car: String?, section: String? = null): Intent =
            Intent(context, CarSettingsActivity::class.java)
                .putExtra(EXTRA_CAR, car)
                .putExtra(EXTRA_SECTION, section)
    }
}
