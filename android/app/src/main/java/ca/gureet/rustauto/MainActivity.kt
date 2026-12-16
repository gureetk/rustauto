package ca.gureet.rustauto

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import ca.gureet.rustauto.carhost.HostSettings
import ca.gureet.rustauto.carhost.HostSettingsActivity
import ca.gureet.rustauto.carhost.VideoSourceChoice

class MainActivity : AppCompatActivity() {
    private lateinit var btnImportCert: Button
    private lateinit var btnStartDesk: Button
    private lateinit var btnStop: Button
    private lateinit var txtCertStatus: TextView
    private lateinit var txtSessionState: TextView
    private lateinit var txtNavApp: TextView
    private lateinit var txtHeadUnit: TextView
    private lateinit var txtVideo: TextView
    private lateinit var txtCarScreen: TextView
    private lateinit var txtFramesSent: TextView
    private lateinit var txtLastError: TextView

    private var pendingCertBytes: ByteArray? = null
    private var pendingCertName: String? = null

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
        if (uri == null) {
            pendingCertBytes = null
            pendingCertName = null
            return@registerForActivityResult
        }
        val read = IdentityStorage.readUriBytes(this, uri)
        val certBytes = read.getOrElse { err ->
            SessionStatusStore.setLastError("Failed to read certificate: ${err.message}")
            return@registerForActivityResult
        }
        pendingCertBytes = certBytes
        pendingCertName = IdentityStorage.resolveDisplayName(this, uri)
        Toast.makeText(this, R.string.pick_key_prompt, Toast.LENGTH_LONG).show()
        pickKeyLauncher.launch(arrayOf("*/*"))
    }

    private val pickKeyLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val certBytes = pendingCertBytes
        val certName = pendingCertName ?: "certificate.pem"
        pendingCertBytes = null
        pendingCertName = null

        if (uri == null || certBytes == null) {
            return@registerForActivityResult
        }
        val keyBytes = IdentityStorage.readUriBytes(this, uri).getOrElse { err ->
            SessionStatusStore.setLastError("Failed to read private key: ${err.message}")
            return@registerForActivityResult
        }

        when (val result = IdentityStorage.importAndSave(this, certBytes, keyBytes, certName)) {
            is IdentityStorage.ImportResult.Success -> {
                SessionStatusStore.update {
                    it.copy(
                        certificateLabel = result.displayName,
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
        txtCertStatus = findViewById(R.id.txtCertStatus)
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
            RustAutoService.startDeskMode(this, RustAutoService.DEFAULT_DESK_PORT)
        }

        btnStop.setOnClickListener {
            RustAutoService.stopSession(this)
        }

        findViewById<Button>(R.id.btnChooseNavApp).setOnClickListener {
            startActivity(Intent(this, HostSettingsActivity::class.java))
        }

        requestNotificationPermissionIfNeeded()
        reloadSavedIdentity()
    }

    override fun onStart() {
        super.onStart()
        SessionStatusStore.addListener(statusListener)
        txtNavApp.text = when (val choice = HostSettings.load(this)) {
            VideoSourceChoice.TestPattern -> getString(R.string.host_settings_test_pattern)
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
                SessionStatusStore.setCertificateLabel(res.displayName)
            }
            IdentityStorage.LoadResult.Missing -> {
                SessionStatusStore.setCertificateLabel(null)
            }
            is IdentityStorage.LoadResult.Failure -> {
                SessionStatusStore.update {
                    it.copy(
                        certificateLabel = null,
                        lastError = res.message,
                    )
                }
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
        txtSessionState.text = status.sessionState
        txtHeadUnit.text = status.headUnit
        txtVideo.text = status.videoInfo
        txtCarScreen.text = status.carApp
        txtFramesSent.text = String.format(java.util.Locale.getDefault(), "%d", status.framesSent)
        txtLastError.text = status.lastError ?: getString(R.string.status_none)

        btnStartDesk.isEnabled = !status.isRunning
        btnStop.isEnabled = status.isRunning
    }
}
