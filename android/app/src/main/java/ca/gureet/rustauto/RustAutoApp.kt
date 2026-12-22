package ca.gureet.rustauto

import android.app.Application
import android.util.Log

class RustAutoApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DriveLog.start(this)
        try {
            RustAuto.nativeInit()
        } catch (err: UnsatisfiedLinkError) {
            Log.e(TAG, "Failed to load librustauto.so", err)
            SessionStatusStore.setLastError("Native library failed to load: ${err.message}")
        }
    }

    companion object {
        private const val TAG = "rustauto"
    }
}
