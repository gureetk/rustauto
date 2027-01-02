package ca.gureet.rustauto.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LayerGuardTest {
    private class FakeLayer(var broken: Boolean) : Layer {
        override fun attach() {}
        override fun update(): Boolean = if (broken) throw IllegalStateException("broken") else true
        override fun draw(renderer: GlRenderer) {}
        override fun detach() {}
    }

    private val failures = mutableListOf<RuntimeException>()
    private val guard = LayerGuard { failures += it }

    @Test
    fun aFailingLayerIsLeftOutAndComesBack() {
        val map = FakeLayer(broken = true)
        val dashboard = FakeLayer(broken = false)
        assertEquals(listOf(dashboard), listOf(map, dashboard).filter { layer -> guard.attempt(layer) { it.update() } != null })
        map.broken = false
        assertEquals(true, guard.attempt(map) { it.update() })
    }

    @Test
    fun aLayerThatKeepsFailingIsReportedOnce() {
        val layer = FakeLayer(broken = true)
        repeat(3) { assertNull(guard.attempt(layer) { it.update() }) }
        guard.keepOnly(listOf(layer))
        guard.attempt(layer) { it.update() }
        assertEquals(1, failures.size)

        // Taken out and put back: that's news.
        guard.keepOnly(emptyList())
        guard.attempt(layer) { it.update() }
        assertEquals(2, failures.size)
    }
}
