package dev.rustauto.app.carhost

import android.content.ComponentName
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Debug-only screen for the host feasibility spike: pick a car app, bind to
 * it as its host, and watch the handshake and the frames it draws. Reached
 * from the "Car app probe" button that MainActivity shows in debuggable
 * builds only.
 */
class CarAppProbeActivity : AppCompatActivity(), CarAppProbe.Listener {
    private lateinit var spinner: Spinner
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var txtFrames: TextView
    private lateinit var preview: ImageView
    private lateinit var txtLog: TextView
    private lateinit var logScroll: ScrollView

    private var apps: List<ComponentName> = emptyList()
    private var probe: CarAppProbe? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (12 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(bars.left + pad, bars.top + pad, bars.right + pad, bars.bottom + pad)
            insets
        }

        root.addView(TextView(this).apply {
            text = "Car app probe (debug)"
            textSize = 20f
        })
        root.addView(TextView(this).apply {
            text = "Binds to a car app as its host, the way Android Auto would, " +
                "and shows what it draws. No head unit needed."
        })

        spinner = Spinner(this)
        root.addView(spinner)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnStart = Button(this).apply {
            text = "Start probe"
            setOnClickListener { startProbe() }
        }
        btnStop = Button(this).apply {
            text = "Stop"
            isEnabled = false
            setOnClickListener { stopProbe() }
        }
        val weight = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        buttons.addView(btnStart, weight)
        buttons.addView(btnStop, LinearLayout.LayoutParams(weight))
        root.addView(buttons)

        txtFrames = TextView(this).apply { text = "Frames: 0" }
        root.addView(txtFrames)

        preview = ImageView(this).apply {
            adjustViewBounds = true
            setBackgroundColor(0xFF202020.toInt())
            minimumHeight = (120 * resources.displayMetrics.density).toInt()
        }
        root.addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        txtLog = TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        logScroll = ScrollView(this).apply { addView(txtLog) }
        root.addView(logScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        loadApps()
    }

    override fun onDestroy() {
        stopProbe()
        super.onDestroy()
    }

    private fun loadApps() {
        apps = CarAppProbe.findCarApps(this)
        val labels = apps.map { cn ->
            val label = runCatching {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(cn.packageName, 0))
            }.getOrDefault(cn.packageName)
            "$label  (${cn.packageName})"
        }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        btnStart.isEnabled = apps.isNotEmpty()
        if (apps.isEmpty()) {
            onLog("No car apps found. Install Vela Maps (app.vela) and reopen this screen.")
        }
    }

    private fun startProbe() {
        val target = apps.getOrNull(spinner.selectedItemPosition) ?: return
        stopProbe()
        txtLog.text = ""
        preview.setImageDrawable(null)
        txtFrames.text = "Frames: 0"
        probe = CarAppProbe(applicationContext, target, this).also { it.start() }
        btnStart.isEnabled = false
        btnStop.isEnabled = true
        spinner.isEnabled = false
    }

    private fun stopProbe() {
        probe?.stop()
        probe = null
        btnStart.isEnabled = apps.isNotEmpty()
        btnStop.isEnabled = false
        spinner.isEnabled = true
    }

    override fun onLog(line: String) {
        txtLog.append(line + "\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onFrame(bitmap: Bitmap, framesSoFar: Long, looksDrawn: Boolean) {
        if (probe == null) return
        preview.setImageBitmap(bitmap)
        txtFrames.text = "Frames: $framesSoFar" + if (looksDrawn) "  (has content)" else "  (blank so far)"
    }
}
