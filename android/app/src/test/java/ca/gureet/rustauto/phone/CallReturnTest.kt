package ca.gureet.rustauto.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallReturnTest {
    private val ask = CallReturn.Step.ASK
    private val giveUp = CallReturn.Step.GIVE_UP

    /** Runs every step that's due until [until], with when each one happened. */
    private fun run(calls: CallReturn, until: Long): List<Pair<Long, CallReturn.Step>> {
        val steps = mutableListOf<Pair<Long, CallReturn.Step>>()
        while (true) {
            val at = calls.nextAt?.takeIf { it <= until } ?: return steps
            assertNull("too early", calls.step(at - 1))
            steps += at to requireNotNull(calls.step(at)) { "nothing to do at $at" }
        }
    }

    @Test
    fun theCarsScreenAfterACallIsAskedForUntilRustautoIsBack() {
        val calls = CallReturn()
        calls.onCall(CallState.ACTIVE, 10_000)
        calls.onCall(null, 60_000)
        assertNull("rustauto is still showing", calls.nextAt)

        calls.onCarScreen(transient = false, now = 61_900)
        // A second after the car's screen came up, which is later than two after the call.
        assertEquals(listOf(62_900L to ask, 65_900L to ask), run(calls, until = 66_000))

        calls.onVideoStarted()
        assertEquals(emptyList<Any>(), run(calls, until = 1_000_000))
    }

    @Test
    fun aCarThatKeepsItsScreenIsAskedThreeTimes() {
        val calls = CallReturn()
        calls.onCall(CallState.RINGING, 10_000)
        calls.onCall(null, 20_000)
        calls.onCarScreen(transient = false, now = 20_100)
        assertEquals(
            listOf(22_000L to ask, 25_000L to ask, 30_000L to ask, 35_000L to giveUp),
            run(calls, until = 1_000_000),
        )
        // The next call that ends on the car's screen isn't why it's there.
        calls.onCall(CallState.RINGING, 2_000_000)
        calls.onCall(null, 2_010_000)
        assertNull(calls.nextAt)
    }

    @Test
    fun itWaitsForTheCallToEnd() {
        val calls = CallReturn()
        calls.onCall(CallState.RINGING, 10_000)
        // The car shows who's calling, and stays there during the call.
        calls.onCarScreen(transient = false, now = 10_500)
        calls.onCall(CallState.ACTIVE, 15_000)
        assertEquals(emptyList<Any>(), run(calls, until = 300_000))

        calls.onCall(null, 300_000)
        assertEquals(listOf(302_000L to ask), run(calls, until = 303_000))
        // Another one rings before the car has answered: hold off again.
        calls.onCall(CallState.RINGING, 303_000)
        assertEquals(emptyList<Any>(), run(calls, until = 400_000))
        calls.onCall(null, 400_000)
        assertEquals(listOf(402_000L to ask, 405_000L to ask), run(calls, until = 405_000))
    }

    @Test
    fun theCarMayKnowAboutTheCallFirst() {
        val calls = CallReturn()
        calls.onCarScreen(transient = false, now = 10_000)
        assertNull(calls.nextAt)
        calls.onCall(CallState.RINGING, 11_500)
        calls.onCall(null, 20_000)
        assertEquals(listOf(22_000L to ask), run(calls, until = 22_000))
    }

    @Test
    fun aCallThatWasOnBeforeTheSessionCounts() {
        val calls = CallReturn(CallState.ACTIVE)
        calls.onCall(CallState.ACTIVE, 1_000)
        calls.onCall(null, 50_000)
        calls.onCarScreen(transient = false, now = 51_000)
        assertEquals(listOf(52_000L to ask), run(calls, until = 52_000))
    }

    @Test
    fun aScreenTheDriverChoseIsLeftAlone() {
        // With the car's own buttons, a while into a call.
        val calls = CallReturn()
        calls.onCall(CallState.ACTIVE, 10_000)
        calls.onCarScreen(transient = false, now = 40_000)
        calls.onCall(null, 60_000)
        assertNull(calls.nextAt)

        // With no call at all.
        calls.onVideoStarted()
        calls.onCarScreen(transient = false, now = 500_000)
        assertNull(calls.nextAt)

        // With the Car screen tile, right after a call.
        calls.onVideoStarted()
        calls.onCall(CallState.ACTIVE, 600_000)
        calls.onCall(null, 610_000)
        calls.onExit(610_500)
        calls.onCarScreen(transient = false, now = 610_600)
        calls.onCall(CallState.RINGING, 611_000)
        calls.onCall(null, 615_000)
        assertNull(calls.nextAt)
    }

    @Test
    fun anExitTheCarNeverAnsweredIsForgotten() {
        val calls = CallReturn()
        calls.onExit(10_000)
        calls.onCall(CallState.RINGING, 60_000)
        calls.onCarScreen(transient = false, now = 60_300)
        calls.onCall(null, 70_000)
        assertEquals(listOf(72_000L to ask), run(calls, until = 72_000))
    }

    @Test
    fun aScreenTheCarSaysIsOnlyForAMomentIsLeftToTheCar() {
        val calls = CallReturn()
        calls.onCall(CallState.RINGING, 10_000)
        calls.onCarScreen(transient = true, now = 10_200)
        calls.onCall(null, 11_000)
        assertNull(calls.nextAt)
    }
}
