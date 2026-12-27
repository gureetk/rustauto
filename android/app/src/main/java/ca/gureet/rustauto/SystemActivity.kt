package ca.gureet.rustauto

import android.net.Uri
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import ca.gureet.rustauto.ui.Page
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * The connection's workings: the certificate, the log to send with a problem,
 * desk mode, and what the session says about itself.
 */
class SystemActivity : Page() {
    /** The certificate chosen in step 1 of an import, while the key is being chosen. */
    private var pendingCert: Uri? = null
    private var exporting = false

    private var shown = SessionStatusStore.snapshot()
    private val statusListener: (SessionStatus) -> Unit = { status ->
        // The frame count changes all the time: not worth building the page for.
        val changed = status.copy(framesSent = 0L) != shown.copy(framesSent = 0L)
        shown = status
        if (changed) refresh()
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
    }

    /** Android may close this screen while the file picker is in front of it. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_CERT, pendingCert?.toString())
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
        val context = this@SystemActivity
        val status = SessionStatusStore.snapshot()
        title(getString(R.string.page_system))
        group(R.string.label_certificate) {
            info(
                R.drawable.ic_ra_key,
                status.certificateLabel ?: getString(R.string.cert_not_imported),
                certificateLine(status),
            )
            action(null, getString(R.string.btn_import_cert)) {
                Toast.makeText(context, R.string.pick_cert_prompt, Toast.LENGTH_SHORT).show()
                pickCertLauncher.launch(arrayOf("*/*"))
            }
        }
        group(R.string.section_help) {
            action(null, getString(R.string.btn_export_logs), getString(R.string.export_logs_hint)) { export() }
        }
        group(R.string.section_desk) {
            action(null, getString(R.string.btn_start_desk), getString(R.string.desk_hint)) {
                if (!SessionStatusStore.snapshot().isRunning) RustAutoService.startDeskMode(context)
            }
        }
        group(R.string.section_session) {
            val none = getString(R.string.status_none)
            info(null, getString(R.string.label_session_state), status.sessionState)
            info(null, getString(R.string.label_head_unit), status.headUnit)
            info(null, getString(R.string.label_video), status.videoInfo)
            info(null, getString(R.string.label_car_screen), status.carApp)
            info(
                null,
                getString(R.string.label_frames_sent),
                String.format(java.util.Locale.getDefault(), "%d", status.framesSent),
            )
            info(null, getString(R.string.label_last_error), status.lastError ?: none)
        }
    }

    private fun export() {
        if (exporting) return
        exporting = true
        Thread({
            val file = LogExport.buildExport(applicationContext)
            runOnUiThread {
                exporting = false
                if (file == null) {
                    Toast.makeText(this, R.string.export_logs_failed, Toast.LENGTH_SHORT).show()
                } else {
                    startActivity(LogExport.shareIntent(this, file))
                }
            }
        }, "rustauto-log-export").start()
    }

    /** What's in the chosen file, or null after showing [problem]. */
    private fun readPem(uri: Uri, problem: Int): ByteArray? =
        IdentityStorage.readUriBytes(this, uri).getOrElse { err ->
            SessionStatusStore.setLastError(getString(problem, IdentityStorage.reason(err)))
            null
        }

    /** "Expires 4 Mar 2027 (in 78 days)", with a hint once that's soon or past. */
    private fun certificateLine(status: SessionStatus): String? {
        if (status.certificateLabel == null) return null
        val notAfter = status.certificateNotAfter ?: return getString(R.string.cert_expiry_unknown)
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
        return when (expiry.level) {
            CertificateExpiry.Level.OK -> line
            CertificateExpiry.Level.SOON -> "$line\n${getString(R.string.cert_expiry_soon_hint)}"
            CertificateExpiry.Level.EXPIRED -> "$line\n${getString(R.string.cert_expired_hint)}"
        }
    }

    private companion object {
        const val STATE_PENDING_CERT = "pending_cert"
    }
}
