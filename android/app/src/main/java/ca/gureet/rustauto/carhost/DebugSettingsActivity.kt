package ca.gureet.rustauto.carhost

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.RadioGroup
import ca.gureet.rustauto.FrameRateLimit
import ca.gureet.rustauto.R
import ca.gureet.rustauto.dashboard.TouchMode

/**
 * Settings to compare on test drives, away from the ones that stay. Each goes
 * once the right value is known from real cars. The frame rate, skipping and
 * how touches are read apply at once; showing touches from the next session.
 */
class DebugSettingsActivity : SettingsPage() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = showPage(R.string.debug_settings_title, R.string.debug_settings_hint)
        addVideoSection(content)
        addTouchSection(content)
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
