package ca.gureet.rustauto

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors

/**
 * The USB connection to the car. It outlives the sessions on it, so the car
 * can start another one without a replug.
 *
 * Rust owns the accessory's file descriptor and reads it until the cable
 * comes out ([RustAuto.nativeOpenUsb]). Android says that an accessory is
 * there only once per connection, and it can't be opened a second time while
 * it's open, so there's never more than one descriptor.
 *
 * Opening can take a quarter of a second ([openOnce]), so it happens on a
 * thread of its own, one at a time. Call everything here from the main thread.
 */
object UsbConnection {
    private const val TAG = "rustauto"

    enum class Outcome {
        OPENED,

        /** The last connection still works, so that's the one to use. */
        STILL_OPEN,
        FAILED,
    }

    private val opener = Executors.newSingleThreadExecutor { Thread(it, "rustauto-usb-open") }

    /** Made on first use, because unit tests have no main looper. */
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** Which connection this is, counted since the app started; 0 before the first. */
    @Volatile
    var number = 0
        private set

    /** Whether the car can start a session on it; false once the cable is out. */
    val isOpen: Boolean
        get() = runCatching { RustAuto.nativeIsUsbOpen() }.getOrDefault(false)

    /** Whether the phone is plugged into a car that asked for Android Auto. */
    fun isPluggedIn(context: Context): Boolean = isOpen || attached(context) != null

    /**
     * Opens [accessory], which was just plugged in or restarted by the car.
     * Then calls [onDone] on the main thread, with null if the connection is
     * open, or else what went wrong.
     */
    fun open(context: Context, accessory: UsbAccessory, onDone: (problem: String?) -> Unit) {
        val app = context.applicationContext
        opener.execute {
            val problem = openNow(app, accessory)
            mainHandler.post { onDone(problem) }
        }
    }

    private fun openNow(context: Context, accessory: UsbAccessory): String? {
        val usb = context.getSystemService(UsbManager::class.java) ?: return context.getString(R.string.usb_none)
        val outcome = try {
            openOnce(
                isOpen = { isOpen },
                // detachFd() on the original ParcelFileDescriptor, so that no copy
                // stays behind in Kotlin and keeps the accessory from being opened again.
                open = { usb.openAccessory(accessory)?.detachFd() },
                sleep = SystemClock::sleep,
                keep = {
                    RustAuto.nativeOpenUsb(it)
                    number++
                },
            )
        } catch (err: Throwable) {
            Log.e(TAG, "openAccessory failed", err)
            return context.getString(R.string.usb_open_failed, err.message ?: err.javaClass.simpleName)
        }
        Log.i(TAG, "USB connection $number: ${outcome.name.lowercase()}")
        return if (outcome == Outcome.FAILED) context.getString(R.string.usb_open_refused) else null
    }

    /**
     * Makes sure there's a connection to wait on, without a replug: the one
     * that's open, or the accessory that's plugged in. Calls [onDone] as
     * [open] does, or right away if there's nothing to open.
     */
    fun reopen(context: Context, onDone: (problem: String?) -> Unit) {
        val accessory = attached(context)
        when {
            isOpen -> onDone(null)
            accessory == null -> onDone(context.getString(R.string.usb_not_plugged_in))
            else -> open(context, accessory, onDone)
        }
    }

    private fun attached(context: Context): UsbAccessory? =
        context.getSystemService(UsbManager::class.java)?.accessoryList?.firstOrNull()

    /**
     * Opens the accessory unless the last connection still works.
     *
     * When the car restarts the connection, the thread that was reading the
     * last one may only just be finding out, and until it lets go the
     * accessory can't be opened. So this tries a few times.
     */
    internal fun openOnce(
        isOpen: () -> Boolean,
        open: () -> Int?,
        sleep: (Long) -> Unit,
        keep: (Int) -> Unit,
    ): Outcome {
        for (attempt in 1..OPEN_ATTEMPTS) {
            if (attempt > 1) sleep(OPEN_RETRY_MS)
            if (isOpen()) continue
            val fd = open() ?: continue
            keep(fd)
            return Outcome.OPENED
        }
        return if (isOpen()) Outcome.STILL_OPEN else Outcome.FAILED
    }

    internal const val OPEN_ATTEMPTS = 6
    internal const val OPEN_RETRY_MS = 50L
}
