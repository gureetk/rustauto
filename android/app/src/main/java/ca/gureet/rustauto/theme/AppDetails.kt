package ca.gureet.rustauto.theme

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.util.Log
import ca.gureet.rustauto.LogNames

/**
 * Other apps' names and icons, by package name, each read once. The session's
 * scene makes one for all its screens, so what's kept goes with the session
 * and an app updated since shows its new icon in the next.
 *
 * Main thread only: it asks the package manager.
 */
class AppDetails(private val context: Context) {
    private val labels = HashMap<String, String>()
    private val circles = HashMap<String, Bitmap?>()
    private val badges = HashMap<String, Bitmap?>()

    /** The app's name, such as "Signal", or [packageName] itself if it isn't installed. */
    fun label(packageName: String): String =
        labels[packageName] ?: label(context, packageName)?.also { labels[packageName] = it } ?: packageName

    /** [packageName]'s icon as a [size]-pixel circle, the same shape for every app, or null if it can't be loaded. */
    fun circle(packageName: String?, size: Int): Bitmap? {
        if (packageName == null || size <= 0) return null
        return circles.cached("$packageName@$size") { icon(packageName) { circle(it, size) } }
    }

    /** The app's icon in its own shape, at most [BADGE_PX] across, for the badge on a conversation's picture. */
    fun badge(packageName: String): Bitmap? = badges.cached(packageName) { icon(packageName) { it.fitWithin(BADGE_PX) } }

    private fun icon(packageName: String, draw: (Drawable) -> Bitmap?): Bitmap? = try {
        draw(context.packageManager.getApplicationIcon(packageName))
    } catch (e: PackageManager.NameNotFoundException) {
        null
    } catch (e: RuntimeException) {
        Log.w("rustauto", "couldn't load ${LogNames.app(packageName)}'s icon", e)
        null
    }

    /** Like `getOrPut`, but keeps a null too, so an icon that won't load isn't tried for every frame. */
    private inline fun HashMap<String, Bitmap?>.cached(key: String, load: () -> Bitmap?): Bitmap? {
        if (containsKey(key)) return this[key]
        return load().also { this[key] = it }
    }

    companion object {
        private const val BADGE_PX = 64

        /** [packageName]'s name, or null if it isn't installed. Any thread. */
        fun label(context: Context, packageName: String): String? = try {
            val pm = context.packageManager
            label(pm, pm.getApplicationInfo(packageName, 0))
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }

        /** [app]'s name, or its package name if that can't be read. Any thread. */
        fun label(pm: PackageManager, app: ApplicationInfo): String = try {
            pm.getApplicationLabel(app).toString()
        } catch (e: RuntimeException) {
            app.packageName
        }

        /**
         * Draws [drawable] as a [size]-pixel circle. An adaptive icon's layers
         * are drawn at 1.5 times the size, as launchers do (108 dp layers
         * showing their middle 72 dp), and cut to a circle; any other icon is
         * drawn at the size and cut the same way, so every app gets the same
         * shape whatever the phone's icon shape setting.
         */
        fun circle(drawable: Drawable, size: Int): Bitmap {
            val square = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(square)
            if (drawable is AdaptiveIconDrawable) {
                val extra = size / 4
                for (layer in listOfNotNull(drawable.background, drawable.foreground)) {
                    layer.setBounds(-extra, -extra, size + extra, size + extra)
                    layer.draw(canvas)
                }
            } else {
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
            }
            // A circle filled with the square, so the edge is antialiased.
            val round = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            paint.shader = BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            Canvas(round).drawCircle(size / 2f, size / 2f, size / 2f, paint)
            square.recycle()
            return round
        }
    }
}
