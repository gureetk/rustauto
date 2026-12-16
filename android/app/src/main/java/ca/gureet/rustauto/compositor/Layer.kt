package ca.gureet.rustauto.compositor

/**
 * One thing the compositor draws into each video frame. Layers are stacked by
 * z order in a [LayerStack]; the compositor attaches, draws and detaches them
 * on its GL thread.
 *
 * Milestone 2 has a car app's map (or the test pattern) at the bottom and a
 * status card above it. Milestone 3 adds the turn-card overlay as one more
 * layer.
 */
interface Layer {
    /** GL thread: create GL objects. A context is current. */
    fun attach()

    /** GL thread: draw into the frame the compositor is building. */
    fun draw(renderer: GlRenderer)

    /** GL thread: free GL objects. The layer may be attached again later. */
    fun detach()
}

/**
 * The layers to draw, bottom to top. Any thread may add or remove a layer;
 * the compositor picks up the change on its next frame.
 */
class LayerStack {
    private class Entry(val layer: Layer, val z: Int, val order: Long)

    private val lock = Any()
    private var entries: List<Entry> = emptyList()
    private var nextOrder = 0L

    /** Adds [layer] at [z]; higher z draws on top. Equal z keeps insertion order. */
    fun add(layer: Layer, z: Int) {
        synchronized(lock) {
            if (entries.any { it.layer === layer }) return
            entries = (entries + Entry(layer, z, nextOrder++))
                .sortedWith(compareBy<Entry> { it.z }.thenBy { it.order })
        }
    }

    fun remove(layer: Layer) {
        synchronized(lock) {
            entries = entries.filterNot { it.layer === layer }
        }
    }

    /** The layers right now, bottom first. */
    fun snapshot(): List<Layer> = synchronized(lock) { entries.map { it.layer } }

    companion object {
        /** The car app's map or the test pattern. */
        const val Z_BASE = 0

        /** Host-drawn cards above the map (turn cards in Milestone 3). */
        const val Z_OVERLAY = 100

        /** Status messages from rustauto itself, above everything. */
        const val Z_STATUS = 200
    }
}
