package ca.gureet.rustauto.carhost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class CarProfilesTest {
    @Test
    fun `a car's id stays the same and differs from another car's`() {
        assertEquals(CarProfiles.idOf("a|b|c"), CarProfiles.idOf("a|b|c"))
        assertNotEquals(CarProfiles.idOf("a|b|c"), CarProfiles.idOf("a|b|d"))
        assertEquals(16, CarProfiles.idOf("a|b|c").length)
    }
}
