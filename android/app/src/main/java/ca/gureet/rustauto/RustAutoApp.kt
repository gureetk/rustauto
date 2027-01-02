package ca.gureet.rustauto

import android.app.Application
import android.util.Log

class RustAutoApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DriveLog.start(this)
        Log.i(TAG, "Starting rustauto ${LogExport.version(this)}")
        UsbStateLog.start(this)
        try {
            RustAuto.nativeInit()
        } catch (err: UnsatisfiedLinkError) {
            Log.e(TAG, "Failed to load librustauto.so", err)
            SessionStatusStore.setLastError(getString(R.string.native_library_failed, err.message ?: err.javaClass.simpleName))
        }
    }

    companion object {
        private const val TAG = "rustauto"
    }
}
