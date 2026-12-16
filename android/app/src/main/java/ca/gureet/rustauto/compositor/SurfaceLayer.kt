package ca.gureet.rustauto.compositor

import android.graphics.Canvas
import android.graphics.SurfaceTexture
import android.opengl.GLES20
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
) : Layer {
    private val lock = Any()
    private val surfaceTexture = SurfaceTexture(false)
    private val texMatrix = FloatArray(16)
    private val frames = AtomicLong(0)
    private val nextFrameCallback = AtomicReference<(() -> Unit)?>(null)

    // Guarded by lock.
    private var texture = 0
    private var released = false
    private var hasImage = false

    /** The producer side. Valid until [release]. */
    val surface: Surface

    /** Where the layer goes in the video frame. */
    @Volatile
    var dest: PixelRect = dest

    /** Hidden layers still consume new frames but aren't drawn. */
    @Volatile
    var visible: Boolean = true

    /** Frames the producer has posted so far. */
    val framesProduced: Long get() = frames.get()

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

    override fun draw(renderer: GlRenderer) {
        synchronized(lock) {
            if (released || texture == 0) return
            try {
                // Latch the newest frame even when hidden so producers never stall.
                surfaceTexture.updateTexImage()
            } catch (e: RuntimeException) {
                Log.w(TAG, "updateTexImage failed", e)
                return
            }
            // The frame listener runs later on a looper, so also check whether
            // a buffer was latched (its timestamp is set).
            if (!hasImage) hasImage = frames.get() > 0L || surfaceTexture.timestamp != 0L
            if (!visible || !hasImage) return
            surfaceTexture.getTransformMatrix(texMatrix)
            renderer.drawExternal(texture, texMatrix, dest)
        }
    }

    override fun detach() {
        synchronized(lock) {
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

    /**
     * Draws with a software canvas into [surface] and posts the result.
     * Returns false if the surface refused. For subclasses that paint locally.
     */
    protected fun paintLocally(paint: (Canvas) -> Unit): Boolean {
        synchronized(lock) {
            if (released) return false
            val canvas = try {
                surface.lockCanvas(null)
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
 * thread, just before each frame is composed: the test pattern and status
 * cards.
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

        /** Paints a whole buffer; [canvas] is the buffer's size. */
        fun paint(canvas: Canvas)
    }

    override fun draw(renderer: GlRenderer) {
        if (visible && painter.needsPaint()) {
            paintLocally(painter::paint)
        }
        super.draw(renderer)
    }
}
