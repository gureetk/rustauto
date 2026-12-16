package ca.gureet.rustauto

import android.app.Activity
import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * Receives `android.hardware.usb.action.USB_ACCESSORY_ATTACHED`, opens the
 * accessory, calls `detachFd()` directly on the original `ParcelFileDescriptor`
 * (NEVER `dup().detachFd()` — see `AGENTS.md` rule 3), hands the raw fd int to
 * [RustAutoService], and finishes immediately.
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

        val usbManager = getSystemService(Context.USB_SERVICE) as? UsbManager
        if (usbManager == null) {
            Log.e(TAG, "UsbManager system service unavailable")
            return
        }

        val pfd = try {
            usbManager.openAccessory(accessory)
        } catch (err: Throwable) {
            Log.e(TAG, "openAccessory failed", err)
            SessionStatusStore.setLastError("USB openAccessory failed: ${err.message}")
            return
        }
        if (pfd == null) {
            val msg = "openAccessory returned null (permission denied or device busy)"
            Log.w(TAG, msg)
            SessionStatusStore.setLastError(msg)
            return
        }

        // Detach on the ORIGINAL ParcelFileDescriptor so no duplicate fd copy
        // lingers in Kotlin (which would block the next USB open with EBUSY).
        val detachedFd = pfd.detachFd()
        try {
            RustAutoService.startUsbMode(this, detachedFd)
        } catch (err: Throwable) {
            Log.e(TAG, "Failed to start RustAutoService for USB fd; closing fd", err)
            RustAutoService.closeDetachedFd(detachedFd)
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
