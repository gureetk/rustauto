package ca.gureet.rustauto

import android.app.Activity
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * Receives `android.hardware.usb.action.USB_ACCESSORY_ATTACHED`, opens the
 * accessory ([UsbConnection]), starts a session on it in [RustAutoService],
 * and finishes immediately.
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleAttachIntent()
        finish()
    }

    private fun handleAttachIntent() {
        if (intent?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) {
            return
        }
        val accessory = extractAccessory()
        if (accessory == null) {
            Log.w(TAG, "USB_ACCESSORY_ATTACHED intent missing EXTRA_ACCESSORY")
            return
        }

        val problem = UsbConnection.open(this, accessory)
        if (problem != null) {
            Log.w(TAG, problem)
            SessionStatusStore.setLastError(problem)
            return
        }
        try {
            RustAutoService.startUsbMode(this)
        } catch (err: Throwable) {
            Log.e(TAG, "Failed to start RustAutoService for USB", err)
            SessionStatusStore.setLastError("Failed to start USB service: ${err.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun extractAccessory(): UsbAccessory? {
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
