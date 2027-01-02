package ca.gureet.rustauto.compositor

/**
 * One thing the compositor draws into each video frame. Layers are stacked by
 * z order in a [LayerStack]; the compositor attaches, updates, draws and
 * detaches them on its GL thread.
 *
 * A car app's map (or the test pattern) is at the bottom, the turn cards
 * above it, and a status card on top.
 */
interface Layer {
    /** GL thread: create GL objects. A context is current. */
    fun attach()

    /**
     * GL thread, whenever a frame is due: take in whatever is new, and say
     * whether [draw] would now put something different in the frame than it
     * last did. Called for hidden layers and skipped frames too, so whoever
     * draws into the layer never waits for the car.
     */
    fun update(): Boolean

    /** GL thread: draw what the last [update] found into the frame the compositor is building. */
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

    /** The car app's map among the layers, while the app draws one; for [mirror]. */
    @Volatile
    var map: MapSource? = null

    /** Where the compositor also draws a copy of [map], if anywhere. */
    @Volatile
    var mirror: MapMirror? = null

    /** Adds [layer] at [z]; higher z draws on top. Equal z keeps insertion order. */
    fun add(layer: Layer, z: Int) {
        synchronized(lock) {
            if (entries.any { it.layer === layer }) return
            entries = (entries + Entry(layer, z, nextOrder++))
                .sortedWith(compareBy<Entry> { it.z }.thenBy { it.order })
        }
    }

    /** Puts [layer] on top of the others at its z. */
    fun raise(layer: Layer) {
        synchronized(lock) {
            val entry = entries.firstOrNull { it.layer === layer } ?: return
            entries = (entries - entry + Entry(layer, entry.z, nextOrder++))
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

        /**
         * The car app's own screen (its template's buttons, lists, search),
         * drawn by rustauto over the map.
         */
        const val Z_TEMPLATE = 100

        /** Status messages from rustauto itself, over the map while the car app starts or fails. */
        const val Z_STATUS = 200

        /**
         * A media app full screen (Now Playing, browsing, search), drawn by
         * rustauto over everything but the rail.
         */
        const val Z_MEDIA = 250

        /**
         * rustauto's dashboard (rail, music player, navigation card), on top
         * so the driver can always switch screens or leave.
         */
        const val Z_DASHBOARD = 300

        /**
         * Messages (Milestone 6): the new-message banner and the conversation
         * panel, over the dashboard and the media screen but never over the
         * rail, which they're laid out beside. With full screen apps the
         * panel is one of them, at [Z_MEDIA].
         */
        const val Z_MESSAGES = 320

        /** Debugging aids over everything, such as where a touch landed. */
        const val Z_DEBUG = 400
    }
}
