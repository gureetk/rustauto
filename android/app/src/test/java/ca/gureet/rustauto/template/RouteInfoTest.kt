package ca.gureet.rustauto.template

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RouteInfoTest {
    @Test
    fun separatorsAroundSpansAreNotANote() {
        // Vela's route row text: a duration span, " · ", a distance span.
        assertNull(RouteInfo.note("   ·   "))
        assertNull(RouteInfo.note(" - | , "))
    }

    @Test
    fun wordsBesideTheFiguresAreKept() {
        assertEquals("Tolls", RouteInfo.note("  ·  · Tolls"))
        assertEquals("I-80 W", RouteInfo.note(" I-80 W "))
        assertEquals("via US 101", RouteInfo.note("via   US 101 ·"))
    }

    @Test
    fun timeIsTheHeadlineAndDistanceGoesUnderIt() {
        val route = RouteInfo("28 min", "12 mi", listOf("I-80 W"))
        assertEquals("28 min", route.headline)
        assertEquals("12 mi · I-80 W", route.detail())
    }

    @Test
    fun aTitleThatRepeatsTheHeaderIsLeftOut() {
        // Vela titles a route with no road summary with the destination, which the header already shows.
        val route = RouteInfo("9 min", "3.1 km", listOf("Blue Bottle Coffee"))
        assertEquals("3.1 km", route.detail(skip = "Blue Bottle Coffee"))
    }

    @Test
    fun distanceAloneIsTheHeadline() {
        val route = RouteInfo(null, "4 mi", listOf("Main St"))
        assertEquals("4 mi", route.headline)
        assertEquals("Main St", route.detail())
    }
}
