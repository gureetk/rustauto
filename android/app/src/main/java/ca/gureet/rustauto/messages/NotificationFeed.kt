package ca.gureet.rustauto.messages

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.lang.ref.WeakReference

/**
 * Passes the phone's notifications from rustauto's notification listener
 * (the one notification access is granted to, `MediaListenerService`) to
 * whoever is watching, which is the car screen during a session. The system
 * runs the listener whenever access is allowed. Only messaging apps'
 * notifications are passed on ([MessagingReader.isMessaging]); with nobody
 * watching they're dropped.
 *
 * Main thread only: the system calls the listener there.
 */
object NotificationFeed {
    interface Watcher {
        fun onPosted(sbn: StatusBarNotification, ranking: NotificationListenerService.RankingMap?)
        fun onRemoved(key: String)

        /** The listener (re)connected: start over from [active]. */
        fun onConnected(active: List<StatusBarNotification>, ranking: NotificationListenerService.RankingMap?) {}
    }

    private var service: WeakReference<NotificationListenerService>? = null
    private val watchers = mutableListOf<Watcher>()

    val connected: Boolean get() = service?.get() != null

    fun watch(watcher: Watcher) {
        if (watcher !in watchers) watchers += watcher
    }

    fun unwatch(watcher: Watcher) {
        watchers -= watcher
    }

    /** The notifications on the phone now, or nothing while the listener isn't connected. */
    fun active(): List<StatusBarNotification> {
        val listener = service?.get() ?: return emptyList()
        return try {
            listener.activeNotifications?.toList().orEmpty()
        } catch (e: RuntimeException) {
            // SecurityException if access was just taken away.
            Log.w(TAG, "messages: couldn't list notifications", e)
            emptyList()
        }
    }

    fun ranking(): NotificationListenerService.RankingMap? = try {
        service?.get()?.currentRanking
    } catch (e: RuntimeException) {
        null
    }

    // Called by the listener service.

    fun connected(listener: NotificationListenerService) {
        service = WeakReference(listener)
        Log.i(TAG, "messages: notification listener connected")
        val active = active()
        val ranking = ranking()
        watchers.toList().forEach { it.onConnected(active, ranking) }
    }

    fun disconnected(listener: NotificationListenerService) {
        if (service?.get() === listener) service = null
        Log.i(TAG, "messages: notification listener disconnected")
    }

    /** A messaging app posted [sbn]. */
    fun posted(sbn: StatusBarNotification, ranking: NotificationListenerService.RankingMap?) {
        watchers.toList().forEach { it.onPosted(sbn, ranking) }
    }

    fun removed(sbn: StatusBarNotification) {
        watchers.toList().forEach { it.onRemoved(sbn.key) }
    }

    private const val TAG = "rustauto"
}
