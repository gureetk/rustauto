package ca.gureet.rustauto.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import ca.gureet.rustauto.mediascreen.ArtKey
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Album art, tab icons, app icons and custom action icons for the media
 * screen, loaded off the main thread and kept, scaled down, in a small cache.
 *
 * Media apps hand Android Auto their art as `content://` or
 * `android.resource://` URIs (some as `https://` URLs, some as bitmaps in the
 * item). Apps that grant read access to Android Auto's package alone can't be
 * read by rustauto; their items show a placeholder. rustauto opens the
 * addresses with its own permissions, so some are refused ([ArtSource]), and
 * web addresses are only loaded for an app that has network access itself.
 *
 * A picture that fails to load is tried again while it's still wanted
 * ([ArtRetry]).
 *
 * [get] may be called from any thread (the painter reads on the GL thread);
 * [request] and [put] on the main thread. [onLoaded] runs on the main thread
 * after a batch of loads finishes.
 */
class MediaArt(private val context: Context, private val onLoaded: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    private val pending = HashSet<String>()
    private val failures = ArtRetry()

    /** What [request] was last asked for, to try again what failed. Main thread, as is [failures]. */
    private var wanted: Collection<ArtKey> = emptyList()
    private val retry = Runnable { request(wanted) }
    private val loader: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "rustauto-art").apply { isDaemon = true }
    }
    /**
     * Which bitmap (by identity, so the app's full-size bitmap isn't kept)
     * each inline key was scaled from, so a repeated item isn't scaled
     * again. Main thread.
     */
    private val sources = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > MAX_SOURCES
    }
    private var notifyPosted = false
    private var stopped = false

    /** The bitmap for [key], if it's loaded. Any thread. */
    fun get(key: ArtKey?): Bitmap? = key?.let { cache.get(it.value) }

    /**
     * Keeps a bitmap the app sent inline (`MediaDescription.getIconBitmap()`,
     * a session's album art) under [name] and returns its key. The same
     * bitmap under the same name isn't scaled again.
     */
    fun put(name: String, bitmap: Bitmap, large: Boolean = false): ArtKey {
        val key = ArtKey("$INLINE$name")
        val identity = System.identityHashCode(bitmap)
        if (sources[key.value] == identity && cache.get(key.value) != null) return key
        sources[key.value] = identity
        scaled(bitmap, if (large) LARGE_PX else THUMB_PX)?.let { cache.put(key.value, it) }
        return key
    }

    /** Whether [key] is a bitmap from [put] that the cache has let go of; [request] can't load it again. */
    fun dropped(key: ArtKey): Boolean = key.value.startsWith(INLINE) && cache.get(key.value) == null

    /** Keeps an icon [drawable] under [key] (app icons), drawn once at the thumbnail size. */
    fun putDrawable(key: ArtKey, drawable: Drawable) {
        if (cache.get(key.value) != null) return
        draw(drawable, THUMB_PX)?.let { cache.put(key.value, it) }
    }

    /**
     * Starts loading [keys] that aren't loaded yet, and keeps trying the ones
     * that fail until the next call asks for others. Call it with none when
     * nothing is on screen.
     */
    fun request(keys: Collection<ArtKey>) {
        if (stopped) return
        wanted = keys
        val now = SystemClock.elapsedRealtime()
        for (key in keys) {
            val value = key.value
            if (value.startsWith(INLINE) || cache.get(value) != null || value in pending || failures.waiting(value, now)) continue
            pending += value
            loader.execute {
                val bitmap = try {
                    load(key)
                } catch (e: Exception) {
                    Log.d(TAG, "art: couldn't load ${describe(value)}: ${e.javaClass.simpleName}")
                    null
                } catch (e: OutOfMemoryError) {
                    Log.w(TAG, "art: out of memory loading ${describe(value)}")
                    null
                }
                main.post {
                    pending -= value
                    if (bitmap != null) {
                        cache.put(value, bitmap)
                        failures.loaded(value)
                    } else {
                        failures.failed(value, SystemClock.elapsedRealtime())
                        scheduleRetry()
                    }
                    if (!notifyPosted) {
                        // One repaint for a batch of loads.
                        notifyPosted = true
                        main.postDelayed({
                            notifyPosted = false
                            if (!stopped) onLoaded()
                        }, BATCH_MS)
                    }
                }
            }
        }
        scheduleRetry()
    }

    /** Asks again once the first wanted picture that failed is due. */
    private fun scheduleRetry() {
        main.removeCallbacks(retry)
        if (stopped) return
        val waiting = wanted.map { it.value }.filter { it !in pending && cache.get(it) == null }
        failures.nextIn(waiting, SystemClock.elapsedRealtime())?.let { main.postDelayed(retry, it) }
    }

    fun stop() {
        stopped = true
        main.removeCallbacks(retry)
        loader.shutdownNow()
    }

    private fun load(key: ArtKey): Bitmap? {
        val value = key.value
        if (value.startsWith(RESOURCE)) {
            // res:<package>:<id>, a custom action's icon.
            val parts = value.removePrefix(RESOURCE).split(':')
            val pkg = parts.getOrNull(0) ?: return null
            val id = parts.getOrNull(1)?.toIntOrNull() ?: return null
            val drawable = context.packageManager.getResourcesForApplication(pkg).getDrawable(id, null)
            return draw(drawable, THUMB_PX)
        }
        val large = value.startsWith(LARGE)
        val uri = Uri.parse(value.removePrefix(LARGE))
        val size = if (large) LARGE_PX else THUMB_PX
        val bytes = when (ArtSource.of(uri.scheme, uri.authority, context.packageName)) {
            ArtSource.WEB -> if (hasNetwork(key.app)) download(uri.toString()) else null
            ArtSource.PROVIDER -> context.contentResolver.openInputStream(uri)?.use { read(it) }
            ArtSource.REFUSED -> null
        } ?: return null
        return decode(bytes, size)
    }

    /**
     * Whether [app] may use the network itself. An app the user cut off (as
     * GrapheneOS's Network switch does) could otherwise send data out in the
     * web addresses it gives rustauto.
     */
    private fun hasNetwork(app: String?): Boolean = app != null &&
        context.packageManager.checkPermission(Manifest.permission.INTERNET, app) == PackageManager.PERMISSION_GRANTED

    private fun download(url: String): ByteArray? {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = NETWORK_TIMEOUT_MS
            connection.readTimeout = NETWORK_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            if (connection.responseCode !in 200..299) null else connection.inputStream.use { read(it) }
        } finally {
            connection.disconnect()
        }
    }

    /** Reads up to [MAX_BYTES]; a bigger image isn't album art. */
    private fun read(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            if (out.size() > MAX_BYTES) return null
        }
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray, size: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= size) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        return scaled(bitmap, size)
    }

    private fun scaled(bitmap: Bitmap, size: Int): Bitmap? = try {
        val longest = max(bitmap.width, bitmap.height)
        if (longest <= size) {
            bitmap
        } else {
            val ratio = size.toFloat() / longest
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).roundToInt().coerceAtLeast(1),
                (bitmap.height * ratio).roundToInt().coerceAtLeast(1),
                true,
            )
        }
    } catch (e: RuntimeException) {
        Log.w(TAG, "art: unusable bitmap", e)
        null
    }

    private fun draw(drawable: Drawable, size: Int): Bitmap? = try {
        val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: size
        val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: size
        val ratio = size.toFloat() / max(w, h)
        val bw = (w * ratio).roundToInt().coerceAtLeast(1)
        val bh = (h * ratio).roundToInt().coerceAtLeast(1)
        Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { bmp ->
            drawable.setBounds(0, 0, bw, bh)
            drawable.draw(Canvas(bmp))
        }
    } catch (e: RuntimeException) {
        Log.w(TAG, "art: couldn't draw an icon", e)
        null
    }

    /** What kind of address a picture has, for the log. The rest can name the app, or what's playing. */
    private fun describe(value: String): String =
        "a picture (${value.removePrefix(LARGE).substringBefore(':', "no scheme")})"

    companion object {
        private const val TAG = "rustauto"
        private const val INLINE = "inline:"
        private const val RESOURCE = "res:"

        /** Prefix for art drawn big (Now Playing), loaded at [LARGE_PX]. */
        private const val LARGE = "large:"
        const val THUMB_PX = 192
        const val LARGE_PX = 512
        private const val CACHE_BYTES = 40 * 1024 * 1024
        private const val MAX_BYTES = 8 * 1024 * 1024
        private const val NETWORK_TIMEOUT_MS = 8_000
        private const val BATCH_MS = 60L
        private const val MAX_SOURCES = 200

        /** The key for art at [uri], which the media app [app] gave, drawn as a thumbnail or [large]. */
        fun uri(uri: String, app: String, large: Boolean = false): ArtKey = ArtKey(if (large) LARGE + uri else uri, app)

        /** The key for drawable resource [id] in [packageName] (a custom action's icon). */
        fun resource(packageName: String, id: Int): ArtKey = ArtKey("$RESOURCE$packageName:$id")

        /** The key for an app's icon; filled in with [putDrawable]. */
        fun appIcon(packageName: String): ArtKey = ArtKey("${INLINE}app:$packageName")
    }
}
