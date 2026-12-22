package ca.gureet.rustauto.messages

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import ca.gureet.rustauto.media.MediaApps

/** A messaging app for the launcher. */
data class MessagingApp(val packageName: String, val label: String)

/**
 * Finds the phone's messaging apps for the launcher: the ones that tell
 * Android Auto they show messages (`<uses name="notification"/>` in their
 * `automotive_app_desc`, as Signal, Molly, WhatsApp and Google Messages do),
 * and any other app rustauto has seen post a message
 * ([MessageSettings.seenApps]), since their messages show on the car screen
 * too.
 */
object MessagingApps {
    private const val TAG = "rustauto"

    /**
     * The installed messaging apps, sorted by name. Reads every installed
     * app's metadata, so call it on a background thread.
     */
    fun find(context: Context): List<MessagingApp> {
        val pm = context.packageManager
        val own = context.packageName
        val installed = try {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
        } catch (e: RuntimeException) {
            Log.w(TAG, "messaging apps: couldn't list the installed apps", e)
            emptyList()
        }
        val found = HashMap<String, MessagingApp>()
        for (app in installed) {
            if (app.packageName == own || !app.enabled) continue
            if (!MediaApps.declares(pm, app, MediaApps.USES_NOTIFICATION, unreadable = false)) continue
            found[app.packageName] = MessagingApp(app.packageName, label(pm, app))
        }
        for (pkg in MessageSettings.seenApps(context)) {
            if (pkg == own || pkg in found) continue
            val app = try {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0)
            } catch (e: PackageManager.NameNotFoundException) {
                // Uninstalled since.
                continue
            }
            if (app.enabled) found[pkg] = MessagingApp(pkg, label(pm, app))
        }
        return found.values.sortedBy { it.label.lowercase() }
    }

    private fun label(pm: PackageManager, app: ApplicationInfo): String = try {
        pm.getApplicationLabel(app).toString()
    } catch (e: RuntimeException) {
        app.packageName
    }
}
