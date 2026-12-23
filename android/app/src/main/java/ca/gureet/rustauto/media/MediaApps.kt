package ca.gureet.rustauto.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.XmlResourceParser
import android.graphics.drawable.Drawable
import android.service.media.MediaBrowserService
import android.util.Log
import ca.gureet.rustauto.LogNames
import org.xmlpull.v1.XmlPullParser

/** A media app with a `MediaBrowserService`, as Android Auto lists it. */
data class MediaApp(
    /** The app's `MediaBrowserService` (or Media3 `MediaLibraryService`, which answers the same intent). */
    val component: ComponentName,
    val label: String,
    val icon: Drawable?,
) {
    val packageName: String get() = component.packageName
}

/**
 * Finds the phone's media apps the way Android Auto does: apps with a
 * service for `android.media.browse.MediaBrowserService` that declare
 * themselves Android Auto media apps (`com.google.android.gms.car.application`
 * metadata pointing at an `automotive_app_desc` with `<uses name="media"/>`).
 *
 * Media3's `MediaLibraryService` apps answer the same intent, since Android
 * Auto still connects through it.
 */
object MediaApps {
    private const val TAG = "rustauto"

    /** Android Auto's metadata on the `<application>`. */
    const val CAR_APPLICATION_METADATA = "com.google.android.gms.car.application"

    /** What a media app declares in its `automotive_app_desc`. */
    const val USES_MEDIA = "media"

    /** What a messaging app declares in its `automotive_app_desc`. */
    const val USES_NOTIFICATION = "notification"

    /** The installed media apps, sorted by name. Reads the package manager; call off the hot path. */
    fun find(context: Context): List<MediaApp> {
        val pm = context.packageManager
        val services = try {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(Intent(MediaBrowserService.SERVICE_INTERFACE), 0)
        } catch (e: RuntimeException) {
            Log.w(TAG, "media apps: couldn't list media browser services", e)
            emptyList()
        }
        val seen = HashSet<String>()
        val found = mutableListOf<MediaApp>()
        for (info in services) {
            val service = info.serviceInfo ?: continue
            val pkg = service.packageName
            if (pkg == context.packageName || !seen.add(pkg)) continue
            val app = try {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA)
            } catch (e: PackageManager.NameNotFoundException) {
                continue
            }
            if (!isAutoMediaApp(pm, app)) continue
            val label = try {
                pm.getApplicationLabel(app).toString()
            } catch (e: RuntimeException) {
                pkg
            }
            val icon = try {
                pm.getApplicationIcon(app)
            } catch (e: RuntimeException) {
                null
            }
            found += MediaApp(ComponentName(pkg, service.name), label, icon)
        }
        return found.sortedBy { it.label.lowercase() }
    }

    /**
     * Whether [app] says it's an Android Auto media app. An app whose
     * description can't be read but has the metadata counts, to err on the
     * side of showing it.
     */
    private fun isAutoMediaApp(pm: PackageManager, app: ApplicationInfo): Boolean =
        declares(pm, app, USES_MEDIA, unreadable = true)

    /**
     * Whether [app]'s Android Auto description (`automotive_app_desc`, from
     * its `com.google.android.gms.car.application` metadata) has
     * `<uses name="[feature]"/>`: "media" for a media app, "notification"
     * for a messaging app. [unreadable] is the answer for an app with the
     * metadata whose description can't be read. [app] needs its metadata
     * (`PackageManager.GET_META_DATA`).
     */
    fun declares(pm: PackageManager, app: ApplicationInfo, feature: String, unreadable: Boolean): Boolean {
        val resource = app.metaData?.getInt(CAR_APPLICATION_METADATA, 0) ?: 0
        if (resource == 0) return false
        return try {
            pm.getResourcesForApplication(app).getXml(resource).use { uses(it, feature) }
        } catch (e: Exception) {
            // A malformed or unreadable description; the metadata alone says it's for cars.
            Log.w(TAG, "car apps: couldn't read ${LogNames.app(app.packageName)}'s automotive_app_desc", e)
            unreadable
        }
    }

    /** Reads an `automotive_app_desc`: `<automotiveApp><uses name="media"/></automotiveApp>`. */
    private fun uses(parser: XmlResourceParser, feature: String): Boolean {
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "uses") {
                if (parser.getAttributeValue(null, "name") == feature) return true
            }
            event = parser.next()
        }
        return false
    }
}
