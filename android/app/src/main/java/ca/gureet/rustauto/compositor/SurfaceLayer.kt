package ca.gureet.rustauto.compositor

import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.opengl.GLES20
import android.opengl.Matrix
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * A layer whose pixels come from whoever draws into [surface]: a car app in
 * another process, or a [CanvasLayer] here.
 *
 * The `SurfaceTexture` is created detached from GL, so [surface] exists as
 * soon as the layer does, before the compositor's GL thread attaches it, and
 * it stays valid after the compositor detaches it. The owner calls [release]
 * once the producer has been told the surface is gone.
 */
open class SurfaceLayer(
    bufferWidth: Int,
    bufferHeight: Int,
    dest: PixelRect,
    /** Names the producer in a log line about its frames every 10 s ([FrameStats]); null logs nothing. */
    statsLabel: String? = null,
) : Layer {
    private val lock = Any()
    private val stats = statsLabel?.let { FrameStats(it) }
    private val surfaceTexture = SurfaceTexture(false)
    private val texMatrix = FloatArray(16)
    private val frames = AtomicLong(0)
    private val nextFrameCallback = AtomicReference<(() -> Unit)?>(null)

    /** What [draw] puts in the frame: the producer's picture from [timestamp], where, how opaque, and cut to what shape. */
    private data class Look(val timestamp: Long, val place: PixelRect, val alpha: Float, val frame: MapFrame?, val fan: Fan?)

    /** A [clip] of a layer [width] x [height] pixels. */
    private data class Fan(val clip: RoundedRect, val width: Int, val height: Int)

    // Guarded by lock.
    private var texture = 0
    private var released = false
    private var hasImage = false

    /** What to draw next, from [update], and what's in the last frame; null for nothing. */
    private var look: Look? = null
    private var drawn: Look? = null

    /** The producer side. Valid until [release]. */
    val surface: Surface

    /** Where the layer goes in the video frame. */
    @Volatile
    var dest: PixelRect = dest

    /** Which part of the picture goes in [dest], or null for all of it. */
    @Volatile
    var frame: MapFrame? = null

    /** Hidden layers still consume new frames but aren't drawn. */
    @Volatile
    var visible: Boolean = true

    /** The whole layer's opacity, 0 to 1, and how far it's moved from [dest] in pixels: for transitions. */
    @Volatile
    var alpha: Float = 1f

    @Volatile
    var offsetX: Int = 0

    @Volatile
    var offsetY: Int = 0

    /** How much the layer is scaled, about ([pivotX], [pivotY]) in [dest]'s pixels, before it's moved: for transitions. */
    @Volatile
    var scale: Float = 1f

    @Volatile
    var pivotX: Int = 0

    @Volatile
    var pivotY: Int = 0

    /** Only this part of the layer is drawn, in [dest]'s pixels before it's scaled: for transitions. Null for all of it. */
    @Volatile
    var clip: RoundedRect? = null

    init {
        surfaceTexture.setDefaultBufferSize(bufferWidth, bufferHeight)
        // Null handler: runs on the creating thread's looper, or the main one.
        surfaceTexture.setOnFrameAvailableListener({
            frames.incrementAndGet()
            nextFrameCallback.getAndSet(null)?.invoke()
        }, null)
        surface = Surface(surfaceTexture)
    }

    /**
     * Runs [callback] once, when the producer next posts a frame. It runs on
     * the looper of the thread that created the layer (the main thread if
     * that thread has none). Replaces any callback still waiting.
     */
    fun notifyNextFrame(callback: () -> Unit) {
        nextFrameCallback.set(callback)
    }

    /** Changes the buffer size producers get from now on, and the destination. */
    fun resize(bufferWidth: Int, bufferHeight: Int, dest: PixelRect) {
        synchronized(lock) {
            if (released) return
            surfaceTexture.setDefaultBufferSize(bufferWidth, bufferHeight)
            this.dest = dest
        }
    }

    override fun attach() {
        synchronized(lock) {
            if (released || texture != 0) return
            val name = GlRenderer.newExternalTexture()
            surfaceTexture.attachToGLContext(name)
            texture = name
        }
    }

    override fun update(): Boolean {
        synchronized(lock) {
            look = latch()
            return look != drawn
        }
    }

    /** Takes the producer's newest frame and returns what to draw, or null for nothing. Holds [lock]. */
    private fun latch(): Look? {
        if (released || texture == 0) return null
        try {
            // Latch the newest frame even when hidden so producers never stall.
            surfaceTexture.updateTexImage()
        } catch (e: RuntimeException) {
            Log.w(TAG, "updateTexImage failed", e)
            return null
        }
        // The queue stamps each frame as it's posted, so a new timestamp is a new picture.
        val timestamp = surfaceTexture.timestamp
        stats?.onDrawn(System.nanoTime(), timestamp)?.let { Log.i(TAG, it) }
        // The frame listener runs later on a looper, so also check whether
        // a buffer was latched (its timestamp is set).
        if (!hasImage) hasImage = frames.get() > 0L || timestamp != 0L
        val opacity = alpha
        if (!shown() || !hasImage || opacity <= 0f) return null
        val at = dest
        return Look(timestamp, placed(at), opacity, frame, clip?.let { Fan(it, at.width, at.height) })
    }

    override fun draw(renderer: GlRenderer) {
        synchronized(lock) {
            val next = look.takeUnless { released || texture == 0 }
            drawn = next
            if (next == null) return
            surfaceTexture.getTransformMatrix(texMatrix)
            next.frame?.let { cropTo(it.shown, it.width, it.height) }
            val fan = next.fan
            if (fan == null) {
                renderer.drawExternal(texture, texMatrix, next.place, next.alpha)
            } else {
                renderer.drawExternal(texture, texMatrix, next.place, next.alpha, fan.clip.fan(fan.width, fan.height))
            }
        }
    }

    /** When the picture last taken in was posted, or null if there's none. GL thread. */
    internal fun pictureTimestamp(): Long? = synchronized(lock) {
        if (released || texture == 0 || !hasImage) null else surfaceTexture.timestamp
    }

    /**
     * Draws [part] of the picture last taken in, which is [width] x [height]
     * pixels, into [dest] of another frame. Changes nothing about what [draw]
     * does. Returns false if there's no picture. GL thread.
     */
    internal fun drawPart(renderer: GlRenderer, part: PixelRect, width: Int, height: Int, dest: PixelRect): Boolean {
        synchronized(lock) {
            if (released || texture == 0 || !hasImage) return false
            surfaceTexture.getTransformMatrix(texMatrix)
            cropTo(part, width, height)
            renderer.drawExternal(texture, texMatrix, dest)
            return true
        }
    }

    /** Narrows [texMatrix] to [part] of a [width] x [height] picture. Holds [lock]. */
    private fun cropTo(part: PixelRect, width: Int, height: Int) {
        // Texture coordinates start at the bottom left.
        Matrix.translateM(texMatrix, 0, part.left / width.toFloat(), 1f - part.bottom / height.toFloat(), 0f)
        Matrix.scaleM(texMatrix, 0, part.width / width.toFloat(), part.height / height.toFloat(), 1f)
    }

    override fun detach() {
        synchronized(lock) {
            look = null
            drawn = null
            if (texture == 0) return
            if (released) {
                GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            } else {
                // Deletes the texture; the surface and its queue stay alive.
                runCatching { surfaceTexture.detachFromGLContext() }
                    .onFailure { Log.w(TAG, "detachFromGLContext failed", it) }
            }
            texture = 0
        }
    }

    /**
     * Frees the surface. After this the producer's next draw fails, so tell it
     * first. Safe from any thread, and safe while still attached.
     */
    fun release() {
        synchronized(lock) {
            if (released) return
            released = true
            nextFrameCallback.set(null)
            surfaceTexture.setOnFrameAvailableListener(null)
            surface.release()
            surfaceTexture.release()
        }
    }

    /** Whether the layer goes in the frame: [visible], or still on its way out for a subclass. */
    protected open fun shown(): Boolean = visible

    /** Where [at] is drawn after [scale] and the offset. */
    private fun placed(at: PixelRect): PixelRect {
        val s = scale
        if (s == 1f) {
            return if (offsetX == 0 && offsetY == 0) at else PixelRect(at.left + offsetX, at.top + offsetY, at.width, at.height)
        }
        val left = at.left + pivotX * (1f - s) + offsetX
        val top = at.top + pivotY * (1f - s) + offsetY
        val width = (at.width * s).roundToInt().coerceAtLeast(1)
        val height = (at.height * s).roundToInt().coerceAtLeast(1)
        return PixelRect(left.roundToInt(), top.roundToInt(), width, height)
    }

    /**
     * Draws with a software canvas into [surface] and posts the result.
     * With [dirty], only that part is painted: the canvas is clipped to it
     * and the rest is kept from the last frame (Android may widen it, up to
     * the whole buffer). Returns false if the surface refused. For
     * subclasses that paint locally.
     */
    protected fun paintLocally(dirty: Rect?, paint: (Canvas) -> Unit): Boolean {
        synchronized(lock) {
            if (released) return false
            val canvas = try {
                surface.lockCanvas(dirty)
            } catch (e: RuntimeException) {
                Log.w(TAG, "lockCanvas failed", e)
                return false
            }
            try {
                paint(canvas)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            return true
        }
    }

    private companion object {
        const val TAG = "rustauto"
    }
}

/**
 * A [SurfaceLayer] that rustauto paints itself with a [Canvas] on the GL
 * thread, in [update], just before each frame is composed: the test pattern,
 * status cards, the dashboard and rustauto's other screens. Its painter can
 * also fade and move the whole layer, which costs no painting
 * ([Painter.motion]).
 */
class CanvasLayer(
    bufferWidth: Int,
    bufferHeight: Int,
    dest: PixelRect,
    private val painter: Painter,
) : SurfaceLayer(bufferWidth, bufferHeight, dest) {
    interface Painter {
        /** True when the next frame should be painted again. */
        fun needsPaint(): Boolean

        /** Paints a whole buffer; [canvas] is the buffer's size (clipped to [dirty]'s answer). */
        fun paint(canvas: Canvas)

        /** The part of the buffer the next paint changes, or null for all of it. Asked just before [paint]. */
        fun dirty(): Rect? = null

        /** The whole layer's opacity and offset at [nowMs] (`SystemClock.uptimeMillis()`). */
        fun motion(nowMs: Long): LayerMotion = LayerMotion.NONE

        /** Still showing something on its way out at [nowMs], after the owner hid the layer. */
        fun lingering(nowMs: Long): Boolean = false
    }

    /**
     * A whole layer's opacity (0 to 1) and offset in pixels, and its [scale]
     * about ([pivotX], [pivotY]) in the layer's pixels, applied first. Only
     * [clip] of it is drawn, if set.
     */
    data class LayerMotion(
        val alpha: Float,
        val dx: Int = 0,
        val dy: Int = 0,
        val scale: Float = 1f,
        val pivotX: Int = 0,
        val pivotY: Int = 0,
        val clip: RoundedRect? = null,
    ) {
        companion object {
            val NONE = LayerMotion(1f)
        }
    }

    @Volatile
    private var nowMs = 0L

    override fun shown(): Boolean = visible || painter.lingering(nowMs)

    override fun update(): Boolean {
        nowMs = SystemClock.uptimeMillis()
        if (shown()) {
            if (painter.needsPaint()) paintLocally(painter.dirty(), painter::paint)
            val motion = painter.motion(nowMs)
            alpha = motion.alpha
            offsetX = motion.dx
            offsetY = motion.dy
            scale = motion.scale
            pivotX = motion.pivotX
            pivotY = motion.pivotY
            clip = motion.clip
        }
        return super.update()
    }
}
