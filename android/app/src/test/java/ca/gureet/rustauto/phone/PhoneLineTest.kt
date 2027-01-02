package ca.gureet.rustauto.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneLineTest {
    private val line = PhoneLine()

    private fun offHook(number: String? = null, dialed: String? = null, answeredHere: Boolean = false, nowMs: Long = 0) =
        line.offHook(number, dialed, answeredHere, nowMs)

    @Test
    fun anAnsweredCallIsTimedFromTheAnswer() {
        line.ringing("111")
        assertTrue(line.isRinging)
        assertEquals(LineCall("111"), line.shown)
        offHook("111", nowMs = 5_000)
        assertFalse(line.isRinging)
        assertEquals(LineCall("111", 5_000), line.shown)
        line.idle()
        assertNull(line.shown)
    }

    @Test
    fun aSecondCallerWhoStopsRingingLeavesTheFirstCall() {
        line.ringing("111")
        offHook("111", nowMs = 5_000)
        line.ringing("222")
        assertEquals(LineCall("222"), line.shown)
        // Android gives the second caller's number here.
        offHook("222", nowMs = 65_000)
        assertEquals(LineCall("111", 5_000), line.shown)
    }

    @Test
    fun aSecondCallAnsweredOnTheCarScreenTakesOver() {
        line.ringing("111")
        offHook("111", nowMs = 5_000)
        line.ringing("222")
        offHook("222", answeredHere = true, nowMs = 65_000)
        assertEquals(LineCall("222", 65_000), line.shown)
    }

    @Test
    fun anOutgoingCallHasItsDialedNumberAndNoTimer() {
        offHook(dialed = "333", nowMs = 5_000)
        assertEquals(LineCall("333"), line.shown)
        line.ringing("222")
        offHook("222", nowMs = 65_000)
        assertEquals(LineCall("333"), line.shown)
    }

    @Test
    fun aNumberThatComesLateIsFilledIn() {
        line.ringing(null)
        assertFalse(line.fillNumber("333"))
        line.ringing("111")
        assertEquals(LineCall("111"), line.shown)
        line.idle()
        assertFalse(line.fillNumber("333"))
        offHook()
        assertTrue(line.fillNumber("333"))
        assertFalse(line.fillNumber("444"))
        assertEquals(LineCall("333"), line.shown)
    }
}
