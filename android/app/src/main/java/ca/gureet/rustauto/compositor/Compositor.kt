package ca.gureet.rustauto.compositor

import android.opengl.EGLSurface
import android.util.Log
import android.view.Surface

/**
 * Composes the layers in [layers] into the video encoder's input surface with
 * OpenGL ES.
 *
 * Milestone 2 uses it as a passthrough: the car app's map surface is drawn
 * into the visible area of each frame, with a status card on top while the
 * app starts. Milestone 3 adds the turn-card overlay as another layer.
 *
 * Everything here runs on the encoder's draw thread, which owns the EGL
 * context: create, use and [release] the compositor on that one thread.
 * The [LayerStack] itself may be changed from any thread.
 */
internal class Compositor(private val layers: LayerStack) {
    /** An encoder input surface wrapped for drawing. */
    class Target internal constructor(
        internal val eglSurface: EGLSurface,
        val width: Int,
        val height: Int,
    )

    private val egl = EglCore()
    private val renderer: GlRenderer
    private val attached = LinkedHashSet<Layer>()
    private var released = false

    init {
        renderer = try {
            GlRenderer()
        } catch (e: RuntimeException) {
            egl.release()
            throw e
        }
    }

    /** Wraps a `MediaCodec` input surface of [width] x [height] pixels. */
    fun createTarget(surface: Surface, width: Int, height: Int): Target =
        Target(egl.createWindowSurface(surface), width, height)

    fun destroyTarget(target: Target) {
        egl.destroySurface(target.eglSurface)
    }

    /**
     * Draws one frame into [target] and posts it to the encoder with
     * presentation time [ptsNanos]. Returns false if the frame couldn't be
     * posted (the encoder's surface is gone).
     */
    fun render(target: Target, ptsNanos: Long): Boolean {
        return try {
            egl.makeCurrent(target.eglSurface)
            val current = syncLayers()
            renderer.beginFrame(target.width, target.height)
            for (layer in current) {
                layer.draw(renderer)
            }
            egl.setPresentationTime(target.eglSurface, ptsNanos)
            val ok = egl.swapBuffers(target.eglSurface)
            if (!ok) Log.e(TAG, "eglSwapBuffers failed: ${EglCore.eglErrorString()}")
            ok
        } catch (e: RuntimeException) {
            Log.e(TAG, "compositor frame failed", e)
            false
        }
    }

    /** Detaches every layer and frees the GL context. Layers stay usable. */
    fun release() {
        if (released) return
        released = true
        runCatching {
            egl.makeCurrentIdle()
            for (layer in attached) {
                runCatching { layer.detach() }.onFailure { Log.w(TAG, "layer detach failed", it) }
            }
            attached.clear()
            renderer.release()
        }.onFailure { Log.w(TAG, "compositor cleanup failed", it) }
        egl.release()
    }

    /** Attaches new layers and detaches removed ones; returns the stack bottom first. */
    private fun syncLayers(): List<Layer> {
        val current = layers.snapshot()
        val iterator = attached.iterator()
        while (iterator.hasNext()) {
            val layer = iterator.next()
            if (current.none { it === layer }) {
                runCatching { layer.detach() }.onFailure { Log.w(TAG, "layer detach failed", it) }
                iterator.remove()
            }
        }
        for (layer in current) {
            if (layer !in attached) {
                try {
                    layer.attach()
                    attached.add(layer)
                } catch (e: RuntimeException) {
                    Log.e(TAG, "layer attach failed", e)
                }
            }
        }
        return current.filter { it in attached }
    }

    private companion object {
        const val TAG = "rustauto"
    }
}
