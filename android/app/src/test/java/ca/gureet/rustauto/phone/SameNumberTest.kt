package ca.gureet.rustauto.phone

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SameNumberTest {
    /**
     * Unit tests run against an android.jar that reports version 0 and throws
     * from every method, naming it. So this sees which comparison a version
     * below Android 12 gets: `areSamePhoneNumber` isn't on Android 10 and 11,
     * and calling it there closes the app.
     */
    @Test
    fun olderAndroidUsesTheOlderComparison() {
        assertEquals(0, Build.VERSION.SDK_INT)
        val e = assertThrows(RuntimeException::class.java) { sameNumber("+1 555 201 0001", "5552010001", "CA") }
        assertTrue(e.message, e.message.orEmpty().startsWith("Method compare in android.telephony.PhoneNumberUtils"))
    }
}
