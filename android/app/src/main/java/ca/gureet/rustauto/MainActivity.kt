package ca.gureet.rustauto

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import ca.gureet.rustauto.carhost.DebugSettingsActivity
import ca.gureet.rustauto.carhost.HostSettings
import ca.gureet.rustauto.carhost.HostSettingsActivity
import ca.gureet.rustauto.carhost.VideoSourceChoice
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

class MainActivity : AppCompatActivity() {
    private lateinit var btnImportCert: Button
    private lateinit var btnStartDesk: Button
    private lateinit var btnStop: Button
    private lateinit var btnRestartPicture: Button
    private lateinit var btnReconnect: Button
    private lateinit var txtCertStatus: TextView
    private lateinit var txtCertExpiry: TextView
    private lateinit var txtSessionState: TextView
    private lateinit var txtNavApp: TextView
    private lateinit var txtHeadUnit: TextView
    private lateinit var txtVideo: TextView
    private lateinit var txtCarScreen: TextView
    private lateinit var txtFramesSent: TextView
    private lateinit var txtLastError: TextView
    private lateinit var defaultTextColor: ColorStateList

    /** The certificate chosen in step 1 of an import, while the key is being chosen. */
    private var pendingCert: Uri? = null

    private val statusListener: (SessionStatus) -> Unit = { status ->
        renderStatus(status)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Foreground service still runs even if notification permission is denied;
        // requesting it ensures the ongoing status notification is visible on Android 13+.
    }

    private val pickCertLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        pendingCert = null
        if (uri == null || readPem(uri, R.string.cert_read_failed) == null) return@registerForActivityResult
        pendingCert = uri
        Toast.makeText(this, R.string.pick_key_prompt, Toast.LENGTH_LONG).show()
        pickKeyLauncher.launch(arrayOf("*/*"))
    }

    private val pickKeyLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val cert = pendingCert
        pendingCert = null
        if (uri == null) return@registerForActivityResult
        if (cert == null) {
            SessionStatusStore.setLastError(getString(R.string.cert_lost))
            return@registerForActivityResult
        }
        val certBytes = readPem(cert, R.string.cert_read_failed) ?: return@registerForActivityResult
        val keyBytes = readPem(uri, R.string.key_read_failed) ?: return@registerForActivityResult

        val certName = IdentityStorage.resolveDisplayName(this, cert)
        when (val result = IdentityStorage.importAndSave(this, certBytes, keyBytes, certName)) {
            is IdentityStorage.ImportResult.Success -> {
                SessionStatusStore.update {
                    it.copy(
                        certificateLabel = result.displayName,
                        certificateNotAfter = result.notAfter,
                        lastError = null,
                    )
                }
            }
            is IdentityStorage.ImportResult.Failure -> {
                SessionStatusStore.setLastError(result.message)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingCert = savedInstanceState?.getString(STATE_PENDING_CERT)?.toUri()
        setContentView(R.layout.activity_main)
        // targetSdk 35+ draws edge to edge: keep content clear of the status
        // bar, navigation bar and display cutout.
        val root = findViewById<android.view.View>(R.id.rootScroll)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        btnImportCert = findViewById(R.id.btnImportCert)
        btnStartDesk = findViewById(R.id.btnStartDesk)
        btnStop = findViewById(R.id.btnStop)
        btnRestartPicture = findViewById(R.id.btnRestartPicture)
        btnReconnect = findViewById(R.id.btnReconnect)
        txtCertStatus = findViewById(R.id.txtCertStatus)
        txtCertExpiry = findViewById(R.id.txtCertExpiry)
        defaultTextColor = txtCertExpiry.textColors
        txtSessionState = findViewById(R.id.txtSessionState)
        txtNavApp = findViewById(R.id.txtNavApp)
        txtHeadUnit = findViewById(R.id.txtHeadUnit)
        txtVideo = findViewById(R.id.txtVideo)
        txtCarScreen = findViewById(R.id.txtCarScreen)
        txtFramesSent = findViewById(R.id.txtFramesSent)
        txtLastError = findViewById(R.id.txtLastError)

        btnImportCert.setOnClickListener {
            Toast.makeText(this, R.string.pick_cert_prompt, Toast.LENGTH_SHORT).show()
            pickCertLauncher.launch(arrayOf("*/*"))
        }

        btnStartDesk.setOnClickListener {
            requestNotificationPermissionIfNeeded()
            RustAutoService.startDeskMode(this)
        }

        btnStop.setOnClickListener {
            RustAutoService.stopSession(this)
        }

        btnRestartPicture.setOnClickListener {
            RustAutoService.restartPicture(this)
        }

        btnReconnect.setOnClickListener {
            requestNotificationPermissionIfNeeded()
            RustAutoService.reconnect(this)
        }

        findViewById<Button>(R.id.btnChooseNavApp).setOnClickListener {
            startActivity(Intent(this, HostSettingsActivity::class.java))
        }

        findViewById<Button>(R.id.btnDebugSettings).setOnClickListener {
            startActivity(Intent(this, DebugSettingsActivity::class.java))
        }

        val btnExportLogs = findViewById<Button>(R.id.btnExportLogs)
        btnExportLogs.setOnClickListener {
            btnExportLogs.isEnabled = false
            Thread({
                val file = LogExport.buildExport(applicationContext)
                runOnUiThread {
                    btnExportLogs.isEnabled = true
                    if (file == null) {
                        Toast.makeText(this, R.string.export_logs_failed, Toast.LENGTH_SHORT).show()
                    } else {
                        startActivity(LogExport.shareIntent(this, file))
                    }
                }
            }, "rustauto-log-export").start()
        }

        requestNotificationPermissionIfNeeded()
        reloadSavedIdentity()
    }

    /** Android may close this screen while the file picker is in front of it. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_CERT, pendingCert?.toString())
    }

    /** What's in the chosen file, or null after showing [problem]. */
    private fun readPem(uri: Uri, problem: Int): ByteArray? =
        IdentityStorage.readUriBytes(this, uri).getOrElse { err ->
            SessionStatusStore.setLastError(getString(problem, IdentityStorage.reason(err)))
            null
        }

    override fun onStart() {
        super.onStart()
        SessionStatusStore.addListener(statusListener)
        txtNavApp.text = when (val choice = HostSettings.load(this)) {
            VideoSourceChoice.TestPattern -> getString(R.string.host_settings_test_pattern)
            VideoSourceChoice.NoMapApp -> getString(R.string.no_map_app)
            is VideoSourceChoice.CarApp -> "${choice.label} (${choice.component.packageName})"
        }
    }

    override fun onStop() {
        SessionStatusStore.removeListener(statusListener)
        super.onStop()
    }

    private fun reloadSavedIdentity() {
        when (val res = IdentityStorage.loadSavedIntoNative(this)) {
            is IdentityStorage.LoadResult.Loaded -> {
                SessionStatusStore.setCertificate(res.displayName, res.notAfter)
            }
            IdentityStorage.LoadResult.Missing -> {
                SessionStatusStore.setCertificate(null, null)
            }
            is IdentityStorage.LoadResult.Failure -> {
                SessionStatusStore.update {
                    it.copy(
                        certificateLabel = null,
                        certificateNotAfter = null,
                        lastError = res.message,
                    )
                }
            }
        }
    }

    /**
     * "Expires 4 Mar 2027 (in 78 days)" under the certificate, in orange
     * with a hint within [CertificateExpiry.WARN_DAYS] days and in red once
     * it has expired.
     */
    private fun renderCertificateExpiry(status: SessionStatus) {
        if (status.certificateLabel == null) {
            txtCertExpiry.visibility = View.GONE
            return
        }
        txtCertExpiry.visibility = View.VISIBLE
        val notAfter = status.certificateNotAfter
        if (notAfter == null) {
            txtCertExpiry.text = getString(R.string.cert_expiry_unknown)
            txtCertExpiry.setTextColor(defaultTextColor)
            txtCertExpiry.setTypeface(null, Typeface.NORMAL)
            return
        }
        val expiry = CertificateExpiry.of(notAfter, Instant.now(), ZoneId.systemDefault())
        val date = expiry.date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
        val line = when {
            expiry.expired && expiry.daysLeft >= 0 -> getString(R.string.cert_expired_today, date)
            expiry.expired -> {
                val ago = (-expiry.daysLeft).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                resources.getQuantityString(R.plurals.cert_expired_ago, ago, date, ago)
            }
            expiry.daysLeft == 0L -> getString(R.string.cert_expires_today, date)
            else -> {
                val days = expiry.daysLeft.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                resources.getQuantityString(R.plurals.cert_expires_in, days, date, days)
            }
        }
        when (expiry.level) {
            CertificateExpiry.Level.OK -> {
                txtCertExpiry.text = line
                txtCertExpiry.setTextColor(defaultTextColor)
                txtCertExpiry.setTypeface(null, Typeface.NORMAL)
            }
            CertificateExpiry.Level.SOON -> {
                txtCertExpiry.text = "⚠ $line\n${getString(R.string.cert_expiry_soon_hint)}"
                txtCertExpiry.setTextColor(WARNING_COLOR)
                txtCertExpiry.setTypeface(null, Typeface.BOLD)
            }
            CertificateExpiry.Level.EXPIRED -> {
                txtCertExpiry.text = "⚠ $line\n${getString(R.string.cert_expired_hint)}"
                txtCertExpiry.setTextColor(EXPIRED_COLOR)
                txtCertExpiry.setTypeface(null, Typeface.BOLD)
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun renderStatus(status: SessionStatus) {
        txtCertStatus.text = status.certificateLabel ?: getString(R.string.cert_not_imported)
        renderCertificateExpiry(status)
        txtSessionState.text = status.sessionState
        txtHeadUnit.text = status.headUnit
        txtVideo.text = status.videoInfo
        val carsOwnScreen = status.screen == ScreenOwner.CAR
        txtCarScreen.text = if (carsOwnScreen) {
            val help = getString(R.string.car_own_screen_help, getString(R.string.show_on_car), getString(R.string.reconnect))
            "${getString(R.string.car_own_screen)}\n$help"
        } else {
            status.carApp
        }
        txtFramesSent.text = String.format(java.util.Locale.getDefault(), "%d", status.framesSent)
        txtLastError.text = status.lastError ?: getString(R.string.status_none)

        btnStartDesk.isEnabled = !status.isRunning
        btnStop.isEnabled = status.isRunning
        btnRestartPicture.isEnabled = status.isRunning && !status.waitingForCar
        btnRestartPicture.setText(if (carsOwnScreen) R.string.show_on_car else R.string.restart_picture)
        btnReconnect.isEnabled = when {
            status.waitingForCar -> false
            status.isRunning -> status.overUsb
            else -> UsbConnection.isPluggedIn(this)
        }
    }

    private companion object {
        const val STATE_PENDING_CERT = "pending_cert"
        val WARNING_COLOR = Color.rgb(232, 113, 10)
        val EXPIRED_COLOR = Color.rgb(217, 48, 37)
    }
}
