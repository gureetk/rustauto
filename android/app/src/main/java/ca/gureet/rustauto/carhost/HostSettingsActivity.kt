package ca.gureet.rustauto.carhost

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import ca.gureet.rustauto.R
import ca.gureet.rustauto.dashboard.PlayerPosition
import ca.gureet.rustauto.dashboard.PortraitPlayerSize
import ca.gureet.rustauto.media.MediaAccess

/**
 * Car screen settings: which navigation app rustauto shows (or the test
 * pattern), where the music player goes, and the notification access the
 * player needs. Choices apply from the next session.
 */
class HostSettingsActivity : AppCompatActivity() {
    private var pad = 0
    private lateinit var mediaStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pad = (16 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val root = ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        content.addView(TextView(this).apply {
            setText(R.string.host_settings_title)
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
        })
        content.addView(hint(R.string.host_settings_hint))

        addNavigationSection(content)
        addPlayerSection(content)
        addPortraitPlayerSection(content)
        addMediaSection(content)

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        // Back from the system's notification access screen.
        mediaStatus.setText(
            if (MediaAccess.granted(this)) R.string.host_settings_media_granted else R.string.host_settings_media_missing,
        )
    }

    private fun addNavigationSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_nav_heading))
        content.addView(hint(R.string.host_settings_nav_hint))
        val group = RadioGroup(this)
        content.addView(group)

        val current = HostSettings.load(this)
        val apps = CarApps.installed(this)

        fun addOption(choice: VideoSourceChoice, title: String, subtitle: String, enabled: Boolean) {
            group.addView(option("$title\n$subtitle", checked = choice == current, enabled = enabled) {
                HostSettings.save(this, choice)
            })
        }

        if (apps.none { it.isNavigation }) content.addView(hint(R.string.host_settings_no_apps), content.indexOfChild(group))
        for (app in apps) {
            val subtitle = if (app.isNavigation) {
                app.component.packageName
            } else {
                getString(R.string.host_settings_not_navigation, app.component.packageName)
            }
            addOption(VideoSourceChoice.CarApp(app.component, app.label), app.label, subtitle, app.isNavigation)
        }
        addOption(
            VideoSourceChoice.TestPattern,
            getString(R.string.host_settings_test_pattern),
            getString(R.string.host_settings_test_pattern_hint),
            enabled = true,
        )
    }

    private fun addPlayerSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_player_heading))
        content.addView(hint(R.string.host_settings_player_hint))
        val group = RadioGroup(this)
        content.addView(group)
        val current = HostSettings.playerPosition(this)
        val choices = listOf(
            PlayerPosition.RIGHT to R.string.host_settings_player_right,
            PlayerPosition.LEFT to R.string.host_settings_player_left,
            PlayerPosition.HIDDEN to R.string.host_settings_player_hidden,
        )
        for ((position, label) in choices) {
            group.addView(option(getString(label), checked = position == current, enabled = true) {
                HostSettings.savePlayerPosition(this, position)
            })
        }
    }

    private fun addPortraitPlayerSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_portrait_heading))
        content.addView(hint(R.string.host_settings_portrait_hint))
        val group = RadioGroup(this)
        content.addView(group)
        val current = HostSettings.portraitPlayerSize(this)
        val choices = listOf(
            PortraitPlayerSize.LARGE to R.string.host_settings_portrait_large,
            PortraitPlayerSize.STANDARD to R.string.host_settings_portrait_standard,
            PortraitPlayerSize.COMPACT to R.string.host_settings_portrait_compact,
        )
        for ((size, label) in choices) {
            group.addView(option(getString(label), checked = size == current, enabled = true) {
                HostSettings.savePortraitPlayerSize(this, size)
            })
        }
    }

    private fun addMediaSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_media_heading))
        content.addView(hint(R.string.host_settings_media_hint))
        mediaStatus = TextView(this).apply {
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, pad / 4, 0, pad / 4)
        }
        content.addView(mediaStatus)
        content.addView(Button(this).apply {
            setText(R.string.host_settings_media_button)
            setOnClickListener { openMediaAccess() }
        })
        content.addView(hint(R.string.host_settings_media_restricted))
    }

    private fun openMediaAccess() {
        try {
            startActivity(MediaAccess.settingsIntent(this))
        } catch (e: ActivityNotFoundException) {
            // Some phones lack the detail screen; fall back to App info.
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()),
            )
        }
    }

    private fun option(label: String, checked: Boolean, enabled: Boolean, onChosen: () -> Unit): RadioButton =
        RadioButton(this).apply {
            id = View.generateViewId()
            text = label
            isEnabled = enabled
            isChecked = checked
            setPadding(pad / 2, pad / 2, 0, pad / 2)
            setOnCheckedChangeListener { _, nowChecked -> if (nowChecked) onChosen() }
        }

    private fun heading(res: Int): TextView = TextView(this).apply {
        setText(res)
        textSize = 18f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, pad * 3 / 2, 0, 0)
    }

    private fun hint(res: Int): TextView = TextView(this).apply {
        setText(res)
        setPadding(0, pad / 4, 0, pad / 4)
    }
}
