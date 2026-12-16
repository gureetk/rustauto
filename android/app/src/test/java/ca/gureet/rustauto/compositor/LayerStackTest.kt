package ca.gureet.rustauto.compositor

import org.junit.Assert.assertEquals
import org.junit.Test

class LayerStackTest {
    private class FakeLayer(val name: String) : Layer {
        override fun attach() {}
        override fun draw(renderer: GlRenderer) {}
        override fun detach() {}
        override fun toString() = name
    }

    @Test
    fun drawsBottomToTopByZ() {
        val stack = LayerStack()
        val status = FakeLayer("status")
        val map = FakeLayer("map")
        val overlay = FakeLayer("overlay")
        stack.add(status, LayerStack.Z_STATUS)
        stack.add(map, LayerStack.Z_BASE)
        stack.add(overlay, LayerStack.Z_OVERLAY)
        assertEquals(listOf(map, overlay, status), stack.snapshot())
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
}
