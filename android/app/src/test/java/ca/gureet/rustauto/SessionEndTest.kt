package ca.gureet.rustauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionEndTest {
    @Test
    fun numbersMatchRust() {
        // SessionEnd::code in crates/aap-core/src/session.rs.
        assertEquals(SessionEnd.FAILED, SessionEnd.fromCode(0))
        assertEquals(SessionEnd.PHONE_STOPPED, SessionEnd.fromCode(1))
        assertEquals(SessionEnd.CAR_STOPPED, SessionEnd.fromCode(2))
        assertEquals(SessionEnd.DISCONNECTED, SessionEnd.fromCode(3))
        assertEquals(SessionEnd.STARTED_OVER, SessionEnd.fromCode(4))
    }

    @Test
    fun onlyAFailureIsAnError() {
        assertTrue(SessionEnd.FAILED.isError)
        assertTrue(SessionEnd.fromCode(99).isError)
        for (end in SessionEnd.entries - SessionEnd.FAILED) assertFalse(end.name, end.isError)
    }
}
