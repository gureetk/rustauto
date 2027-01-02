package ca.gureet.rustauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbStateLogTest {
    private val charging = ChargingState(
        plugged = 2,
        status = 2,
        level = 80,
        millivolts = 4100,
        tenthsCelsius = 315,
        microamps = 450_000,
    )

    @Test
    fun saysHowFarTheUsbConnectionGot() {
        assertEquals("disconnected", UsbState(false, configured = false, accessory = false).toString())
        assertEquals(
            "connected, not configured, not accessory mode",
            UsbState(true, configured = false, accessory = false).toString(),
        )
        assertEquals(
            "connected, configured, accessory mode",
            UsbState(true, configured = true, accessory = true).toString(),
        )
    }

    @Test
    fun saysWhatFeedsThePhone() {
        assertEquals(
            "plugged into USB power, charging, battery 80 percent, 4100 mV, 31 degrees, current 450 mA",
            charging.toString(),
        )
        assertEquals(
            "not plugged in, discharging, battery 80 percent, 4100 mV, 31 degrees",
            charging.copy(plugged = 0, status = 3, microamps = Int.MIN_VALUE).toString(),
        )
    }

    @Test
    fun onlyTheSupplyCountsAsAChange() {
        assertTrue(charging.copy(level = 81, millivolts = 4110, microamps = 0).sameSupply(charging))
        assertFalse(charging.copy(plugged = 0).sameSupply(charging))
        assertFalse(charging.copy(status = 4).sameSupply(charging))
        assertFalse(charging.sameSupply(null))
    }
}
