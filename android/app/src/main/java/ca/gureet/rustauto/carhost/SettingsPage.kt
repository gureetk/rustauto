package ca.gureet.rustauto.carhost

import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** A scrolling page of settings on the phone, and the pieces it's made of. */
abstract class SettingsPage : AppCompatActivity() {
    protected val pad: Int by lazy { (16 * resources.displayMetrics.density).toInt() }

    /** Shows the page with its [title] and an [intro] under it, and returns the column to add settings to. */
    protected fun showPage(title: Int, intro: Int): LinearLayout {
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
            setText(title)
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
        })
        content.addView(hint(intro))
        setContentView(root)
        return content
    }

    protected fun option(label: String, checked: Boolean, enabled: Boolean, onChosen: () -> Unit): RadioButton =
        RadioButton(this).apply {
            id = View.generateViewId()
            text = label
            isEnabled = enabled
            isChecked = checked
            setPadding(pad / 2, pad / 2, 0, pad / 2)
            setOnCheckedChangeListener { _, nowChecked -> if (nowChecked) onChosen() }
        }

    protected fun switch(res: Int, checked: Boolean, onChanged: (Boolean) -> Unit): SwitchCompat =
        switch(getString(res), checked, onChanged)

    protected fun switch(label: String, checked: Boolean, onChanged: (Boolean) -> Unit): SwitchCompat =
        SwitchCompat(this).apply {
            text = label
            isChecked = checked
            textSize = 16f
            setPadding(pad / 2, pad / 2, 0, pad / 2)
            setOnCheckedChangeListener { _, on -> onChanged(on) }
        }

    protected fun subheading(res: Int): TextView = TextView(this).apply {
        setText(res)
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, pad, 0, 0)
    }

    protected fun heading(res: Int): TextView = TextView(this).apply {
        setText(res)
        textSize = 18f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, pad * 3 / 2, 0, 0)
    }

    protected fun hint(res: Int): TextView = TextView(this).apply {
        setText(res)
        setPadding(0, pad / 4, 0, pad / 4)
    }
}
