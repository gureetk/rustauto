package ca.gureet.rustauto.carhost

import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import ca.gureet.rustauto.R

/**
 * Host settings: choose which navigation app rustauto shows on the car
 * screen, or the test pattern. The choice applies from the next session.
 */
class HostSettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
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
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        content.addView(TextView(this).apply {
            setText(R.string.host_settings_hint)
            setPadding(0, pad / 2, 0, pad / 2)
        })

        val group = RadioGroup(this)
        content.addView(group)

        val current = HostSettings.load(this)
        val apps = CarApps.installed(this)

        fun addOption(choice: VideoSourceChoice, title: String, subtitle: String, enabled: Boolean) {
            val button = RadioButton(this).apply {
                id = View.generateViewId()
                text = "$title\n$subtitle"
                isEnabled = enabled
                isChecked = choice == current
                setPadding(pad / 2, pad / 2, 0, pad / 2)
            }
            group.addView(button)
            button.setOnCheckedChangeListener { _, checked ->
                if (checked) {
                    HostSettings.save(this, choice)
                    finish()
                }
            }
        }

        for (app in apps) {
            val subtitle = if (app.isNavigation) {
                app.component.packageName
            } else {
                getString(R.string.host_settings_not_navigation, app.component.packageName)
            }
            addOption(VideoSourceChoice.CarApp(app.component, app.label), app.label, subtitle, app.isNavigation)
        }
        if (apps.none { it.isNavigation }) {
            content.addView(TextView(this).apply {
                setText(R.string.host_settings_no_apps)
                setPadding(0, pad / 2, 0, pad / 2)
            }, 2)
        }
        addOption(
            VideoSourceChoice.TestPattern,
            getString(R.string.host_settings_test_pattern),
            getString(R.string.host_settings_test_pattern_hint),
            enabled = true,
        )

        setContentView(root)
    }
}
