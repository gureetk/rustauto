package ca.gureet.rustauto.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DialWatchTest {
    private val watch = DialWatch()

    @Test
    fun anEmergencyNumberSaysToUseThePhoneAtOnce() {
        assertFalse(watch.placed("112", DialResult.EMERGENCY, canSeeCalls = true, nowMs = 0))
        val notice = watch.notice!!
        assertEquals("Call 112 from your phone", notice.title)
        assertTrue("Press call on your phone" in notice.detail)
        // It stays until the driver taps OK.
        assertNull(watch.check(60_000))
        assertEquals(notice, watch.notice)
        watch.dismiss()
        assertNull(watch.notice)
    }

    @Test
    fun aCallThatNeverStartsIsReported() {
        assertTrue(watch.placed("5550100", DialResult.PLACED, canSeeCalls = true, nowMs = 1_000))
        assertNull(watch.check(1_000 + DialWatch.WAIT_MS - 1))
        assertNull(watch.notice)
        assertEquals("5550100", watch.check(1_000 + DialWatch.WAIT_MS))
        assertNotNull(watch.notice)
        // Once.
        watch.dismiss()
        assertNull(watch.check(60_000))
        assertNull(watch.notice)
    }

    @Test
    fun aCallThatStartsIsNot() {
        watch.placed("5550100", DialResult.PLACED, canSeeCalls = true, nowMs = 0)
        // Even one that ends again before the wait is over.
        watch.onCall()
        assertNull(watch.check(60_000))
        assertNull(watch.notice)
    }

    @Test
    fun withoutSeeingCallsNothingIsClaimed() {
        assertFalse(watch.placed("5550100", DialResult.PLACED, canSeeCalls = false, nowMs = 0))
        assertNull(watch.check(60_000))
        assertNull(watch.notice)
    }

    @Test
    fun aRefusedCallIsReportedAtOnce() {
        watch.placed("5550100", DialResult.FAILED, canSeeCalls = false, nowMs = 0)
        assertNotNull(watch.notice)
        watch.placed("5550100", DialResult.NOT_ALLOWED, canSeeCalls = false, nowMs = 0)
        assertTrue("Allow Phone" in watch.notice!!.detail)
    }

    @Test
    fun aCallClearsTheNotice() {
        watch.placed("112", DialResult.EMERGENCY, canSeeCalls = true, nowMs = 0)
        watch.onCall()
        assertNull(watch.notice)
    }
}
