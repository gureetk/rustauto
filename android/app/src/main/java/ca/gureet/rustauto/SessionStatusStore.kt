package ca.gureet.rustauto

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference

data class SessionStatus(
    val certificateLabel: String? = null,
    val sessionState: String = "Idle",
    val headUnit: String = "—",
    val videoInfo: String = "—",
    /** What the car screen is showing: the car app and how it's doing, or the test pattern. */
    val carApp: String = "—",
    val framesSent: Long = 0L,
    val lastError: String? = null,
    val isRunning: Boolean = false,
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

    fun setCertificateLabel(label: String?) {
        update { it.copy(certificateLabel = label) }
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
