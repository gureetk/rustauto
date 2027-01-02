package ca.gureet.rustauto.phone

import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class BackgroundLoadTest {
    /** What was posted to the main thread and hasn't run yet. */
    private val posted = LinkedBlockingQueue<() -> Unit>()
    private val load = BackgroundLoad(Executors.newSingleThreadExecutor()) { posted.put(it) }

    private fun nextPosted(): () -> Unit {
        val next = posted.poll(5, TimeUnit.SECONDS)
        assertNotNull(next)
        return next!!
    }

    @Test
    fun aResultIsHandedOver() {
        val used = mutableListOf<String>()
        load.run({ "names" }) { used += it }
        nextPosted()()
        assertEquals(listOf("names"), used)
        load.close()
    }

    @Test
    fun aResultAfterTheSessionEndedIsDropped() {
        val used = mutableListOf<String>()
        load.run({ "names" }) {
            used += it
            load.run({ "more" }) { more -> used += more }
        }
        val late = nextPosted()
        load.close()
        late()
        assertEquals(emptyList<String>(), used)
    }

    @Test
    fun nothingStartsOnceClosed() {
        load.close()
        // The worker has shut down and would refuse this.
        load.run({ "names" }) { }
        assertEquals(0, posted.size)
    }
}
