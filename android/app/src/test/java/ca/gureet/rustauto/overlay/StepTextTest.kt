package ca.gureet.rustauto.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

class StepTextTest {
    @Test
    fun theRoadCanStandAloneBesideTheArrow() {
        assertEquals(
            listOf("Turn right onto 5th St", "5th St"),
            StepText.standalone(listOf("Turn right onto 5th St", "5th St")),
        )
    }

    @Test
    fun anExitsNumberIsNeverDropped() {
        val sign = listOf("Exit 72B toward CA 113 N, Woodland", "Exit 72B toward CA 113 N", "CA 113 N / Woodland", "CA 113 N")
        assertEquals(sign.take(2), StepText.standalone(sign))
    }

    @Test
    fun noTextIsNoText() {
        assertEquals(emptyList<String>(), StepText.standalone(emptyList()))
    }
}
