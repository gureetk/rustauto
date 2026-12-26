package ca.gureet.rustauto.carhost

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import ca.gureet.rustauto.DriverDisplayChoice
import ca.gureet.rustauto.DriverDisplayState
import ca.gureet.rustauto.FrameRateLimit
import ca.gureet.rustauto.R
import ca.gureet.rustauto.SessionStatus
import ca.gureet.rustauto.SessionStatusStore
import ca.gureet.rustauto.dashboard.TouchMode

/**
 * Settings to compare on test drives, away from the ones that stay. Each goes
 * once the right value is known from real cars. The frame rate, skipping and
 * how touches are read apply at once, and so do claiming navigation and which
 * picture the driver display shows; showing touches and turning the driver
 * display on or off from the next session.
 */
class DebugSettingsActivity : SettingsPage() {
    private var driverDisplayStatus: TextView? = null
    private val statusListener: (SessionStatus) -> Unit = { showDriverDisplay(it.driverDisplay) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = showPage(R.string.debug_settings_title, R.string.debug_settings_hint)
        addVideoSection(content)
        addTouchSection(content)
        addDriverDisplaySection(content)
    }

    override fun onStart() {
        super.onStart()
        SessionStatusStore.addListener(statusListener)
    }

    override fun onStop() {
        SessionStatusStore.removeListener(statusListener)
        super.onStop()
    }

    /** To find out whether the car shows rustauto behind the steering wheel, and when. */
    private fun addDriverDisplaySection(content: LinearLayout) {
        content.addView(heading(R.string.driver_display_heading))
        content.addView(hint(R.string.driver_display_hint))
        driverDisplayStatus = hint(R.string.driver_display_off).also { content.addView(it) }
        val group = RadioGroup(this)
        content.addView(group)
        val current = HostSettings.driverDisplay(this)
        val choices = listOf(
            DriverDisplayChoice.OFF to R.string.driver_display_choice_off,
            DriverDisplayChoice.TEST_PICTURE to R.string.driver_display_choice_picture,
            DriverDisplayChoice.MAP to R.string.driver_display_choice_map,
            DriverDisplayChoice.APP_MAP to R.string.driver_display_choice_app_map,
        )
        for ((choice, label) in choices) {
            group.addView(option(getString(label), checked = choice == current, enabled = true) {
                HostSettings.saveDriverDisplay(this, choice)
            })
        }
        content.addView(switch(R.string.driver_display_fade, HostSettings.driverDisplayFade(this)) {
            HostSettings.saveDriverDisplayFade(this, it)
        })
        content.addView(switch(R.string.driver_display_arrival, HostSettings.driverDisplayArrival(this)) {
            HostSettings.saveDriverDisplayArrival(this, it)
        })
        content.addView(switch(R.string.driver_display_claim, HostSettings.claimNavigation(this)) {
            HostSettings.saveClaimNavigation(this, it)
        })
    }

    private fun showDriverDisplay(state: DriverDisplayState) {
        driverDisplayStatus?.setText(
            when (state) {
                DriverDisplayState.OFF -> R.string.driver_display_off
                DriverDisplayState.WAITING -> R.string.driver_display_waiting
                DriverDisplayState.SHOWING -> R.string.driver_display_showing
                DriverDisplayState.HIDDEN -> R.string.driver_display_hidden
                DriverDisplayState.UNAVAILABLE -> R.string.driver_display_unavailable
            },
        )
    }

    /** For a car whose picture falls behind or freezes. */
    private fun addVideoSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_video_heading))
        content.addView(hint(R.string.host_settings_video_hint))
        content.addView(subheading(R.string.host_settings_video_rate))
        val group = RadioGroup(this)
        content.addView(group)
        val current = HostSettings.videoTuning(this)
        val choices = listOf(
            FrameRateLimit.FPS_24 to R.string.host_settings_video_24,
            FrameRateLimit.FPS_30 to R.string.host_settings_video_30,
            FrameRateLimit.FPS_60 to R.string.host_settings_video_60,
        )
        for ((limit, label) in choices) {
            group.addView(option(getString(label), checked = limit == current.limit, enabled = true) {
                HostSettings.saveFrameRateLimit(this, limit)
            })
        }
        content.addView(switch(R.string.host_settings_video_skip, current.skipUnchanged) {
            HostSettings.saveSkipUnchanged(this, it)
        })
    }

    /** For a car whose taps land in the wrong place. */
    private fun addTouchSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_touch_heading))
        content.addView(hint(R.string.host_settings_touch_hint))
        val group = RadioGroup(this)
        content.addView(group)
        val current = HostSettings.touchMode(this)
        val choices = listOf(
            TouchMode.AUTO to R.string.host_settings_touch_auto,
            TouchMode.SHOWN to R.string.host_settings_touch_shown,
            TouchMode.FRAME to R.string.host_settings_touch_frame,
            TouchMode.PIXELS to R.string.host_settings_touch_pixels,
        )
        for ((mode, label) in choices) {
            group.addView(option(getString(label), checked = mode == current, enabled = true) {
                HostSettings.saveTouchMode(this, mode)
            })
        }
        content.addView(switch(R.string.host_settings_show_touches, HostSettings.showTouches(this)) {
            HostSettings.saveShowTouches(this, it)
        })
    }
}
