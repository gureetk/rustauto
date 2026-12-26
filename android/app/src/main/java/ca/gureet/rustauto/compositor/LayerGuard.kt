package ca.gureet.rustauto.compositor

import java.util.Collections
import java.util.IdentityHashMap

/**
 * Keeps one failing layer from taking the whole frame with it. The layer is
 * tried again on the next frame, so [onFailure] hears only of its first
 * failure for as long as [keepOnly] names it.
 */
internal class LayerGuard(private val onFailure: (RuntimeException) -> Unit) {
    private val reported = Collections.newSetFromMap(IdentityHashMap<Layer, Boolean>())

    /** Runs [step] of [layer] and returns its result, or null if it failed. */
    fun <T : Any> attempt(layer: Layer, step: (Layer) -> T): T? = try {
        step(layer)
    } catch (e: RuntimeException) {
        if (reported.add(layer)) onFailure(e)
        null
    }

    /** Forgets every layer that isn't in [layers]. */
    fun keepOnly(layers: List<Layer>) {
        reported.removeAll { old -> layers.none { it === old } }
    }
}
