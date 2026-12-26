package ca.gureet.rustauto.projection

import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.LayerStack
import ca.gureet.rustauto.compositor.PixelRect

/**
 * One layer rustauto paints over the whole visible area, at height [z]. Its
 * surface is made when video first starts ([addTo]), since its size isn't
 * known before.
 *
 * Main thread only, except [release].
 */
class SceneLayer(private val painter: CanvasLayer.Painter, private val z: Int, visible: Boolean = true) {
    @Volatile
    private var layer: CanvasLayer? = null

    /** Whether it's drawn. A painter may still finish its way out after it's hidden ([CanvasLayer.Painter.lingering]). */
    var visible: Boolean = visible
        set(value) {
            field = value
            layer?.visible = value
        }

    /** Makes the surface, covering [content], and puts it in [layers]. */
    fun addTo(layers: LayerStack, content: PixelRect) {
        val created = CanvasLayer(content.width, content.height, content, painter)
        created.visible = visible
        layer = created
        layers.add(created, z)
    }

    fun resize(content: PixelRect) {
        layer?.resize(content.width, content.height, content)
    }

    fun removeFrom(layers: LayerStack) {
        layer?.let { layers.remove(it) }
    }

    /** Puts it on top of the layers at the same height. */
    fun raise(layers: LayerStack) {
        layer?.let { layers.raise(it) }
    }

    /** Frees the surface. Any thread. */
    fun release() {
        layer?.release()
    }
}
