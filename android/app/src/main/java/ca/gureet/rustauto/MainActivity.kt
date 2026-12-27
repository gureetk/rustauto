package ca.gureet.rustauto

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import ca.gureet.rustauto.carhost.CarProfiles
import ca.gureet.rustauto.carhost.CarSettingsActivity
import ca.gureet.rustauto.carhost.HostSettings
import ca.gureet.rustauto.carhost.PhoneFeaturesActivity
import ca.gureet.rustauto.carhost.VideoSourceChoice
import ca.gureet.rustauto.media.MediaAccess
import ca.gureet.rustauto.ui.Page
import java.time.Instant
import java.time.ZoneId

/**
 * The app's first screen: how the connection to the car is doing and what can
 * be done about it, anything still to set up, then the cars and the settings.
 */
class MainActivity : Page() {
    private var shown = SessionStatusStore.snapshot()
    private val statusListener: (SessionStatus) -> Unit = { status ->
        // The frame count changes all the time: not worth building the page for.
        val changed = status.copy(framesSent = 0L) != shown.copy(framesSent = 0L)
        shown = status
        if (changed) refresh()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Foreground service still runs even if notification permission is denied;
        // requesting it ensures the ongoing status notification is visible on Android 13+.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        reloadSavedIdentity()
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
        val status = SessionStatusStore.snapshot()
        title(getString(R.string.app_name), back = false)
        connection(status)
        setup(status)
        cars(status)
        group(R.string.section_features) {
            link(R.drawable.ic_ra_message, getString(R.string.page_messages), getString(R.string.page_messages_summary)) {
                open(PhoneFeaturesActivity.Section.MESSAGES)
            }
            link(R.drawable.ic_ra_phone, getString(R.string.page_calls), getString(R.string.page_calls_summary)) {
                open(PhoneFeaturesActivity.Section.CALLS)
            }
            link(R.drawable.ic_ra_music, getString(R.string.page_music), getString(R.string.page_music_summary)) {
                open(PhoneFeaturesActivity.Section.MUSIC)
            }
        }
        group(R.string.section_app) {
            link(R.drawable.ic_ra_system, getString(R.string.page_system), getString(R.string.page_system_summary)) {
                openSystem()
            }
        }
    }

    /** The state of the session, its last error, and the buttons that act on it. */
    private fun LinearLayout.connection(status: SessionStatus) {
        val car = status.carId?.let { CarProfiles.get(this@MainActivity, it) }
        val carsOwnScreen = status.screen == ScreenOwner.CAR
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            val headline = when {
                !status.isRunning -> getString(R.string.home_not_connected)
                status.waitingForCar -> getString(R.string.waiting_for_car)
                car != null -> car.name
                else -> status.sessionState
            }
            addView(text(headline, 24f, R.color.ra_on_hero))
            val detail = when {
                !status.isRunning -> getString(R.string.home_plug_in)
                status.waitingForCar -> getString(R.string.waiting_for_car_hint)
                carsOwnScreen -> getString(R.string.car_own_screen) + "\n" +
                    getString(R.string.car_own_screen_help, getString(R.string.show_on_car), getString(R.string.reconnect))
                car != null -> status.carApp
                else -> null
            }
            detail?.let { addView(text(it, 15f, R.color.ra_on_hero)) }
            status.lastError?.let {
                addView(text(it, 14f, R.color.ra_error).apply { setPadding(0, dp(8), 0, 0) })
            }
        }
        val canReconnect = when {
            status.waitingForCar -> false
            status.isRunning -> status.overUsb
            else -> UsbConnection.isPluggedIn(this@MainActivity)
        }
        val buttons = mutableListOf<android.view.View>()
        if (status.isRunning && !status.waitingForCar) {
            val label = getString(if (carsOwnScreen) R.string.show_on_car else R.string.restart_picture)
            buttons += button(label, filled = true) { RustAutoService.restartPicture(this@MainActivity) }
        }
        if (canReconnect) {
            buttons += button(getString(R.string.reconnect), filled = !status.isRunning) {
                requestNotificationPermissionIfNeeded()
                RustAutoService.reconnect(this@MainActivity)
            }
        }
        if (status.isRunning) {
            buttons += button(getString(R.string.btn_stop), filled = false) {
                RustAutoService.stopSession(this@MainActivity)
            }
        }
        // One button a line: the labels are long, and fit at any font size.
        for (button in buttons) {
            card.addView(
                button,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(12) },
            )
        }
        group {
            colorRes = R.color.ra_hero
            custom(card)
        }
    }

    /** What's missing before the car screen can work, each leading to where it's fixed. */
    private fun LinearLayout.setup(status: SessionStatus) {
        val context = this@MainActivity
        val expiry = status.certificateNotAfter?.let { CertificateExpiry.of(it, Instant.now(), ZoneId.systemDefault()) }
        val certificate = when {
            status.certificateLabel == null -> R.string.setup_certificate
            expiry?.expired == true -> R.string.setup_certificate_expired
            expiry?.level == CertificateExpiry.Level.SOON -> R.string.setup_certificate_soon
            else -> null
        }
        val noMap = HostSettings.load(context) == VideoSourceChoice.NoMapApp
        val noAccess = !MediaAccess.granted(context)
        if (certificate == null && !noMap && !noAccess) return
        group(R.string.section_setup) {
            certificate?.let {
                link(R.drawable.ic_ra_warning, getString(it), getString(R.string.setup_certificate_hint)) { openSystem() }
            }
            if (noMap) info(R.drawable.ic_ra_warning, getString(R.string.no_map_app), getString(R.string.host_settings_no_apps))
            if (noAccess) {
                link(R.drawable.ic_ra_warning, getString(R.string.setup_notifications), getString(R.string.setup_notifications_hint)) {
                    open(PhoneFeaturesActivity.Section.MESSAGES)
                }
            }
        }
    }

    private fun LinearLayout.cars(status: SessionStatus) {
        val context = this@MainActivity
        group(R.string.section_cars) {
            for (car in CarProfiles.all(context)) {
                val own = HostSettings.ownSettings(context, car.id)
                val summary = when {
                    status.isRunning && status.carId == car.id -> getString(R.string.car_connected_now)
                    own == 0 -> getString(R.string.car_follows_defaults)
                    else -> resources.getQuantityString(R.plurals.car_own_settings, own, own)
                }
                link(R.drawable.ic_ra_car, car.name, summary) {
                    startActivity(CarSettingsActivity.intent(context, car.id))
                }
            }
            link(R.drawable.ic_ra_system, getString(R.string.cars_defaults), getString(R.string.cars_defaults_summary)) {
                startActivity(CarSettingsActivity.intent(context, null))
            }
        }
    }

    private fun open(section: PhoneFeaturesActivity.Section) =
        startActivity(PhoneFeaturesActivity.intent(this, section))

    private fun openSystem() = startActivity(Intent(this, SystemActivity::class.java))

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
}
