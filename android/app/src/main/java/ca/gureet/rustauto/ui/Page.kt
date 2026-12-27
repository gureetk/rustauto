package ca.gureet.rustauto.ui

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatRadioButton
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import ca.gureet.rustauto.R
import kotlin.math.roundToInt

/**
 * One screen of the phone app: a large title, then groups of rows on rounded
 * cards, in the style of Android's own settings. [build] fills it in, and
 * [refresh] runs that again, so every row shows what's saved now.
 */
abstract class Page : AppCompatActivity() {
    private lateinit var scroll: ScrollView
    private lateinit var column: LinearLayout

    /** Fills [column] with the page as it is now. */
    protected abstract fun build(column: LinearLayout)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(32))
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(column)
        }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)
        // The bars are see-through: their icons have to stand out against the page.
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, scroll).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    /** Builds the page again, where it was scrolled to. */
    protected fun refresh() {
        val y = scroll.scrollY
        column.removeAllViews()
        build(column)
        scroll.post { scroll.scrollTo(0, y) }
    }

    protected fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    protected fun color(res: Int): Int = ContextCompat.getColor(this, res)

    protected fun text(value: CharSequence, size: Float, colorRes: Int = R.color.ra_on_surface): TextView =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color(colorRes))
        }

    /** The page's title, with a back arrow above it on all but the first page. */
    protected fun LinearLayout.title(value: CharSequence, back: Boolean = true) {
        if (back) {
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_ra_back)
                    imageTintList = ColorStateList.valueOf(color(R.color.ra_on_surface))
                    contentDescription = getString(R.string.back)
                    scaleType = ImageView.ScaleType.CENTER
                    background = ripple(null, dp(24).toFloat())
                    setOnClickListener { finish() }
                },
                LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = -dp(12) },
            )
        }
        addView(
            text(value, 32f).apply { setPadding(dp(8), dp(if (back) 8 else 40), dp(8), dp(12)) },
        )
    }

    /** Small print under a group, or an explanation above one. */
    protected fun LinearLayout.note(value: CharSequence, colorRes: Int = R.color.ra_on_surface_variant) {
        addView(text(value, 14f, colorRes).apply { setPadding(dp(16), dp(8), dp(16), dp(4)) })
    }

    protected fun LinearLayout.note(res: Int) = note(getString(res))

    /** A titled card of rows. Rows added in [rows] get the shared corners. */
    protected fun LinearLayout.group(title: Int? = null, rows: Group.() -> Unit) {
        if (title != null) {
            addView(
                text(getString(title), 14f, R.color.ra_primary).apply {
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setPadding(dp(16), dp(20), dp(16), dp(8))
                },
            )
        } else {
            addView(View(context), LinearLayout.LayoutParams(1, dp(12)))
        }
        val card = Group()
        card.rows()
        card.views.forEachIndexed { i, view ->
            val top = if (i == 0) CORNER else INNER_CORNER
            val bottom = if (i == card.views.lastIndex) CORNER else INNER_CORNER
            val shape = GradientDrawable().apply {
                setColor(color(card.colorRes))
                val t = dp(top).toFloat()
                val b = dp(bottom).toFloat()
                cornerRadii = floatArrayOf(t, t, t, t, b, b, b, b)
            }
            val padding = intArrayOf(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
            view.background = if (view.isClickable) ripple(shape, dp(top).toFloat()) else shape
            view.setPadding(padding[0], padding[1], padding[2], padding[3])
            addView(
                view,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { if (i > 0) topMargin = dp(2) },
            )
        }
    }

    private fun ripple(content: GradientDrawable?, radius: Float): RippleDrawable {
        val mask = GradientDrawable().apply {
            setColor(-1)
            cornerRadius = radius
        }
        val press = ColorStateList.valueOf((color(R.color.ra_on_surface) and 0x00FFFFFF) or 0x1F000000)
        return RippleDrawable(press, content, if (content == null) mask else null)
    }

    /** A filled or tonal pill button. */
    protected fun button(label: CharSequence, filled: Boolean, onClick: () -> Unit): TextView =
        text(label, 15f, if (filled) R.color.ra_on_primary else R.color.ra_on_tonal).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(20), dp(8), dp(20), dp(8))
            isClickable = true
            isFocusable = true
            val shape = GradientDrawable().apply {
                setColor(color(if (filled) R.color.ra_primary else R.color.ra_tonal))
                cornerRadius = dp(24).toFloat()
            }
            background = RippleDrawable(
                ColorStateList.valueOf(0x33808080),
                shape,
                null,
            )
            setOnClickListener { onClick() }
        }

    /** The rows of one card. */
    protected inner class Group {
        val views = mutableListOf<View>()
        var colorRes = R.color.ra_card

        fun custom(view: View) {
            views += view
        }

        /** A row that opens something: an [icon], a [title], what's chosen now, and an arrow. */
        fun link(icon: Int?, title: CharSequence, summary: CharSequence?, onClick: () -> Unit) {
            val row = row(icon, title, summary, iconColor = R.color.ra_primary)
            row.addView(
                ImageView(this@Page).apply {
                    setImageResource(R.drawable.ic_ra_chevron)
                    imageTintList = ColorStateList.valueOf(color(R.color.ra_on_surface_variant))
                },
            )
            clickable(row, onClick)
        }

        /** A row that only says something. */
        fun info(icon: Int?, title: CharSequence, summary: CharSequence?, iconColor: Int = R.color.ra_primary) {
            views += row(icon, title, summary, iconColor)
        }

        /** A row that does something when tapped, such as export the log. */
        fun action(icon: Int?, title: CharSequence, summary: CharSequence? = null, onClick: () -> Unit) {
            clickable(row(icon, title, summary, iconColor = R.color.ra_primary), onClick)
        }

        fun toggle(
            title: CharSequence,
            summary: CharSequence? = null,
            checked: Boolean,
            enabled: Boolean = true,
            onChanged: (Boolean) -> Unit,
        ) {
            val row = row(null, title, summary)
            val switch = SwitchCompat(this@Page).apply {
                thumbDrawable = ContextCompat.getDrawable(context, R.drawable.switch_thumb)
                trackDrawable = ContextCompat.getDrawable(context, R.drawable.switch_track)
                showText = false
                switchMinWidth = dp(52)
                isChecked = checked
                isEnabled = enabled
                setOnCheckedChangeListener { _, on -> onChanged(on) }
            }
            row.addView(switch)
            row.isEnabled = enabled
            row.alpha = if (enabled) 1f else DISABLED_ALPHA
            clickable(row) { if (enabled) switch.toggle() }
        }

        /** One of several to pick from. */
        fun choice(
            title: CharSequence,
            summary: CharSequence? = null,
            selected: Boolean,
            enabled: Boolean = true,
            onChosen: () -> Unit,
        ) {
            val row = row(null, title, summary)
            row.addView(
                AppCompatRadioButton(this@Page).apply {
                    isChecked = selected
                    isEnabled = enabled
                    isClickable = false
                    isFocusable = false
                },
            )
            row.alpha = if (enabled) 1f else DISABLED_ALPHA
            clickable(row) {
                if (enabled && !selected) {
                    onChosen()
                    refresh()
                }
            }
        }

        /**
         * A value from [min] to [max] in [step]s. [label] words it, [onMoved]
         * hears it as the finger moves and [onSet] once it lifts.
         */
        fun slider(
            value: Int,
            min: Int,
            max: Int,
            step: Int,
            label: (Int) -> CharSequence,
            onMoved: (Int) -> Unit = {},
            onSet: (Int) -> Unit,
        ) {
            val words = text(label(value), 16f)
            val bar = SeekBar(this@Page).apply {
                this.max = (max - min) / step
                progress = (value - min) / step
                progressDrawable = ContextCompat.getDrawable(context, R.drawable.slider_track)
                thumb = ContextCompat.getDrawable(context, R.drawable.slider_thumb)
                splitTrack = false
                setPadding(dp(4), dp(8), dp(4), dp(8))
                contentDescription = words.text
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                        val now = min + progress * step
                        words.text = label(now)
                        bar.contentDescription = words.text
                        onMoved(now)
                        // Keys and accessibility move it without a finger to lift.
                        if (fromUser && !bar.isPressed) onSet(now)
                    }

                    override fun onStartTrackingTouch(bar: SeekBar) = Unit

                    override fun onStopTrackingTouch(bar: SeekBar) = onSet(min + bar.progress * step)
                })
            }
            views += LinearLayout(this@Page).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(10))
                addView(words)
                addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
            }
        }

        private fun row(
            icon: Int?,
            title: CharSequence,
            summary: CharSequence?,
            iconColor: Int = R.color.ra_primary,
        ): LinearLayout = LinearLayout(this@Page).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            if (icon != null) {
                addView(
                    FrameLayout(context).apply {
                        addView(
                            ImageView(context).apply {
                                setImageResource(icon)
                                imageTintList = ColorStateList.valueOf(color(iconColor))
                            },
                        )
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { marginEnd = dp(16) },
                )
            }
            val words = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(title, 16f))
                if (!summary.isNullOrEmpty()) addView(text(summary, 14f, R.color.ra_on_surface_variant))
            }
            addView(
                words,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) },
            )
        }

        private fun clickable(row: View, onClick: () -> Unit) {
            row.isClickable = true
            row.isFocusable = true
            row.setOnClickListener { onClick() }
            views += row
        }
    }

    private companion object {
        const val CORNER = 24
        const val INNER_CORNER = 6
        const val DISABLED_ALPHA = 0.5f
    }
}
