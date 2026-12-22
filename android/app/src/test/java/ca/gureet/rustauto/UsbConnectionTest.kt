package ca.gureet.rustauto

import org.junit.Assert.assertEquals
import org.junit.Test

class UsbConnectionTest {
    /** For how many tries the thread that reads the last connection still holds the accessory. */
    private var heldFor = 0

    /** For how many tries Android refuses to open it after that. */
    private var refusedFor = 0
    private var now = 0
    private var opened = 0
    private val kept = mutableListOf<Int>()

    private fun open(): UsbConnection.Outcome = UsbConnection.openOnce(
        isOpen = { now < heldFor },
        open = {
            opened++
            if (now < heldFor + refusedFor) null else 7
        },
        sleep = { now++ },
        keep = { kept += it },
    )

    @Test
    fun opensAFreshAccessoryAtOnce() {
        assertEquals(UsbConnection.Outcome.OPENED, open())
        assertEquals(listOf(7), kept)
        assertEquals(0, now)
    }

    @Test
    fun waitsForTheLastConnectionToLetGo() {
        heldFor = 2
        refusedFor = 1
        assertEquals(UsbConnection.Outcome.OPENED, open())
        assertEquals(listOf(7), kept)
        assertEquals(3, now)
    }

    @Test
    fun neverOpensItASecondTimeWhileTheLastConnectionWorks() {
        heldFor = Int.MAX_VALUE
        assertEquals(UsbConnection.Outcome.STILL_OPEN, open())
        assertEquals(0, opened)
        assertEquals(emptyList<Int>(), kept)
    }

    @Test
    fun givesUpOnAnAccessoryThatCannotBeOpened() {
        refusedFor = Int.MAX_VALUE
        assertEquals(UsbConnection.Outcome.FAILED, open())
        assertEquals(UsbConnection.OPEN_ATTEMPTS, opened)
        assertEquals(emptyList<Int>(), kept)
    }
}
