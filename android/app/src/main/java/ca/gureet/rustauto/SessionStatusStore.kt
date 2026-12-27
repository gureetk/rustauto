package ca.gureet.rustauto

import android.os.Handler
import android.os.Looper
import java.time.Instant
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference

/** Whose picture the car screen shows, as far as the car has said. */
enum class ScreenOwner {
    /** The car hasn't said yet: not connected, or still connecting. */
    UNKNOWN,
    RUSTAUTO,

    /** The car's own screen; rustauto is still connected. */
    CAR,
}

data class SessionStatus(
    val certificateLabel: String? = null,
    /** When the imported certificate expires; null if none is imported or it couldn't be read. */
    val certificateNotAfter: Instant? = null,
    val sessionState: String = "Idle",
    val headUnit: String = "—",
    /** The connected car's [ca.gureet.rustauto.carhost.CarProfile.id], once it has said who it is. */
    val carId: String? = null,
    val videoInfo: String = "—",
    /** What the car screen is showing: the car app and how it's doing, or the test pattern. */
    val carApp: String = "—",
    val screen: ScreenOwner = ScreenOwner.UNKNOWN,
    val driverDisplay: DriverDisplayState = DriverDisplayState.OFF,
    val framesSent: Long = 0L,
    val lastError: String? = null,
    val isRunning: Boolean = false,
    /** The session runs over USB, not in desk mode. */
    val overUsb: Boolean = false,
    /** Nothing to do until the car starts the session. */
    val waitingForCar: Boolean = false,
)

/**
 * Process-local observable status holder shared between [RustAutoService] and
 * [MainActivity]. Listeners are always notified on the Android main thread.
 */
object SessionStatusStore {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val current = AtomicReference(SessionStatus())
    private val listeners = CopyOnWriteArraySet<(SessionStatus) -> Unit>()

    fun snapshot(): SessionStatus = current.get()

    fun addListener(listener: (SessionStatus) -> Unit) {
        listeners.add(listener)
        val snap = current.get()
        mainHandler.post { listener(snap) }
    }

    fun removeListener(listener: (SessionStatus) -> Unit) {
        listeners.remove(listener)
    }

    fun update(transform: (SessionStatus) -> SessionStatus) {
        while (true) {
            val prev = current.get()
            val next = transform(prev)
            if (current.compareAndSet(prev, next)) {
                dispatch(next)
                return
            }
        }
    }

    fun setCertificate(label: String?, notAfter: Instant?) {
        update { it.copy(certificateLabel = label, certificateNotAfter = notAfter) }
    }

    fun setLastError(error: String?) {
        update { it.copy(lastError = error) }
    }

    private fun dispatch(status: SessionStatus) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for (listener in listeners) {
                listener(status)
            }
        } else {
            mainHandler.post {
                val latest = current.get()
                for (listener in listeners) {
                    listener(latest)
                }
            }
        }
    }
}
