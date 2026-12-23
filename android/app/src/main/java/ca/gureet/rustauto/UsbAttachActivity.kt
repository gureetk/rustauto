package ca.gureet.rustauto

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * Receives `android.hardware.usb.action.USB_ACCESSORY_ATTACHED`, opens the
 * accessory ([UsbConnection]), starts a session on it in [RustAutoService],
 * and finishes. It shows nothing. It stays until the service has started,
 * because Android limits what an app with no activity in front can start.
 */
class UsbAttachActivity : Activity() {
    /** Connections still being opened. */
    private var opening = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleAttachIntent(intent)
    }

    /** The car restarted the connection while the last one was still being opened. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAttachIntent(intent)
    }

    private fun handleAttachIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) {
            finish()
            return
        }
        val accessory = extractAccessory(intent)
        if (accessory == null) {
            Log.w(TAG, "USB_ACCESSORY_ATTACHED intent missing EXTRA_ACCESSORY")
            finish()
            return
        }

        // Not tied to this activity: the session has to start even if Android closes it first.
        val app = applicationContext
        opening++
        UsbConnection.open(app, accessory) { problem ->
            if (problem == null) startSession(app) else fail(problem)
            if (--opening == 0) finish()
        }
    }

    private fun startSession(app: Context) {
        try {
            RustAutoService.startUsbMode(app)
        } catch (err: Throwable) {
            Log.e(TAG, "Failed to start RustAutoService for USB", err)
            fail(app.getString(R.string.usb_service_failed, err.message ?: err.javaClass.simpleName))
        }
    }

    private fun fail(problem: String) {
        Log.w(TAG, problem)
        SessionStatusStore.setLastError(problem)
    }

    @Suppress("DEPRECATION")
    private fun extractAccessory(intent: Intent): UsbAccessory? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }
    }

    companion object {
        private const val TAG = "rustauto"
    }
}
