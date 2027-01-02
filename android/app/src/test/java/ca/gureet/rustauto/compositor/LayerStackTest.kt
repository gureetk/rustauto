package ca.gureet.rustauto.compositor

import org.junit.Assert.assertEquals
import org.junit.Test

class LayerStackTest {
    private class FakeLayer(val name: String) : Layer {
        override fun attach() {}
        override fun update() = false
        override fun draw(renderer: GlRenderer) {}
        override fun detach() {}
        override fun toString() = name
    }

    @Test
    fun drawsBottomToTopByZ() {
        val stack = LayerStack()
        val dashboard = FakeLayer("dashboard")
        val map = FakeLayer("map")
        val status = FakeLayer("status")
        stack.add(dashboard, LayerStack.Z_DASHBOARD)
        stack.add(map, LayerStack.Z_BASE)
        stack.add(status, LayerStack.Z_STATUS)
        assertEquals(listOf(map, status, dashboard), stack.snapshot())
    }

    @Test
    fun equalZKeepsInsertionOrder() {
        val stack = LayerStack()
        val a = FakeLayer("a")
        val b = FakeLayer("b")
        stack.add(a, 5)
        stack.add(b, 5)
        assertEquals(listOf(a, b), stack.snapshot())
    }

    @Test
    fun addingTwiceIsIgnoredAndRemoveWorks() {
        val stack = LayerStack()
        val a = FakeLayer("a")
        val b = FakeLayer("b")
        stack.add(a, 0)
        stack.add(a, 10)
        stack.add(b, 1)
        assertEquals(listOf(a, b), stack.snapshot())
        stack.remove(a)
        assertEquals(listOf(b), stack.snapshot())
    }

    @Test
    fun raisingPutsALayerOverItsEqualsOnly() {
        val stack = LayerStack()
        val a = FakeLayer("a")
        val b = FakeLayer("b")
        val above = FakeLayer("above")
        stack.add(a, 5)
        stack.add(b, 5)
        stack.add(above, 6)
        stack.raise(a)
        assertEquals(listOf(b, a, above), stack.snapshot())
        // One that isn't there stays out.
        stack.raise(FakeLayer("other"))
        assertEquals(listOf(b, a, above), stack.snapshot())
    }
}
