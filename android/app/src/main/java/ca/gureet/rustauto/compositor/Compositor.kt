package ca.gureet.rustauto.compositor

import android.opengl.EGLSurface
import android.util.Log
import android.view.Surface

/**
 * Composes the layers in [layers] into the video encoder's input surface with
 * OpenGL ES.
 *
 * The car app's map surface is drawn into the visible area of each frame,
 * with the turn cards above it and a status card on top while the app
 * starts.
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
    private val guard = LayerGuard { Log.e(TAG, "a layer failed; leaving it out of the picture while it does", it) }

    /** The layers as of the last [update], bottom first, and the ones in the last frame. */
    private var stack: List<Layer> = emptyList()
    private var drawnStack: List<Layer> = emptyList()

    /** The last [update] failed, so there's no frame to draw. */
    private var updateFailed = false
    private var released = false

    /** The mirror last drawn into, its surface wrapped for drawing, and what's in it. */
    private var mirrored: MapMirror? = null
    private var mirrorSurface: EGLSurface? = null
    private var mirroredMap: MapSource? = null
    private var mirroredTimestamp = 0L
    private var mirrorFailed = false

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
     * Takes in what's new on every layer. Returns whether the next frame
     * would look different from the last one drawn. A layer that fails is
     * left out of the frame. If [target] fails, it returns true and [render]
     * then returns false.
     */
    fun update(target: Target): Boolean {
        return try {
            updateFailed = false
            egl.makeCurrent(target.eglSurface)
            var changed = false
            // Every layer, even once one has changed: each has to take in its newest picture.
            stack = syncLayers().filter { layer ->
                val updated = guard.attempt(layer) { it.update() }
                if (updated == true) changed = true
                updated != null
            }
            changed || stack != drawnStack
        } catch (e: RuntimeException) {
            Log.e(TAG, "compositor update failed", e)
            updateFailed = true
            true
        }
    }

    /**
     * Draws one frame into [target], as the last [update] left the layers,
     * and posts it to the encoder with presentation time [ptsNanos]. Returns
     * false if the frame couldn't be posted (the encoder's surface is gone).
     */
    fun render(target: Target, ptsNanos: Long): Boolean {
        if (updateFailed) return false
        return try {
            egl.makeCurrent(target.eglSurface)
            renderer.beginFrame(target.width, target.height)
            for (layer in stack) {
                guard.attempt(layer) { it.draw(renderer) }
            }
            drawnStack = stack
            egl.setPresentationTime(target.eglSurface, ptsNanos)
            val ok = egl.swapBuffers(target.eglSurface)
            if (!ok) Log.e(TAG, "eglSwapBuffers failed: ${EglCore.eglErrorString()}")
            ok
        } catch (e: RuntimeException) {
            Log.e(TAG, "compositor frame failed", e)
            false
        }
    }

    /**
     * Draws the map, as last taken in, into [LayerStack.mirror] if it's new.
     * Call after [update]. Never throws: a copy that fails is given up on, and
     * the main screen carries on.
     */
    fun mirrorMap() {
        val mirror = layers.mirror
        if (mirror !== mirrored) {
            destroyMirrorSurface()
            mirrored = mirror
            mirrorFailed = false
            mirroredMap = null
        }
        if (mirror == null || mirrorFailed) return
        val map = layers.map?.takeIf { it.layer in attached }
        val timestamp = map?.layer?.pictureTimestamp()
        if (!mirror.wanted || map == null || timestamp == null) {
            mirror.live = false
            mirroredMap = null
            return
        }
        if (map === mirroredMap && timestamp == mirroredTimestamp) return
        try {
            val surface = mirrorSurface ?: egl.createWindowSurface(mirror.layer.surface).also {
                mirrorSurface = it
                egl.makeCurrent(it)
                egl.dontWaitForConsumer()
                Log.i(TAG, "copying the map to the driver display at ${mirror.width}x${mirror.height}")
            }
            egl.makeCurrent(surface)
            renderer.beginFrame(mirror.width, mirror.height)
            val whole = PixelRect(0, 0, mirror.width, mirror.height)
            if (!map.layer.drawPart(renderer, map.crop(mirror.width, mirror.height), map.width, map.height, whole)) return
            if (!egl.swapBuffers(surface)) throw GlException("eglSwapBuffers failed: ${EglCore.eglErrorString()}")
            mirroredMap = map
            mirroredTimestamp = timestamp
            mirror.live = true
        } catch (e: RuntimeException) {
            Log.e(TAG, "copying the map to the driver display failed; giving up on it", e)
            mirrorFailed = true
            mirror.live = false
            destroyMirrorSurface()
        }
    }

    /**
     * Keeps [LayerStack.mirror] going while the main screen takes no frames:
     * takes in the map alone and copies it. Returns whether there's a copy to
     * keep going.
     */
    fun mirrorMapWhileIdle(): Boolean {
        if (layers.mirror?.wanted != true) return false
        return try {
            egl.makeCurrentIdle()
            syncLayers()
            layers.map?.layer?.takeIf { it in attached }?.update()
            mirrorMap()
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "copying the map while the main screen is paused failed", e)
            false
        }
    }

    private fun destroyMirrorSurface() {
        mirrorSurface?.let { surface -> runCatching { egl.destroySurface(surface) } }
        mirrorSurface = null
    }

    /** Detaches every layer and frees the GL context. Layers stay usable. */
    fun release() {
        if (released) return
        released = true
        runCatching {
            egl.makeCurrentIdle()
            destroyMirrorSurface()
            for (layer in attached) {
                runCatching { layer.detach() }.onFailure { Log.w(TAG, "layer detach failed", it) }
            }
            attached.clear()
            stack = emptyList()
            drawnStack = emptyList()
            renderer.release()
        }.onFailure { Log.w(TAG, "compositor cleanup failed", it) }
        egl.release()
    }

    /** Attaches new layers and detaches removed ones; returns the stack bottom first. */
    private fun syncLayers(): List<Layer> {
        val current = layers.snapshot()
        guard.keepOnly(current)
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
                guard.attempt(layer) {
                    it.attach()
                    attached.add(it)
                }
            }
        }
        return current.filter { it in attached }
    }

    private companion object {
        const val TAG = "rustauto"
    }
}
