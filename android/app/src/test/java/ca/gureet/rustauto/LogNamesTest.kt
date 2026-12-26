package ca.gureet.rustauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogNamesTest {
    private val packages = setOf("com.example.bank", "org.example.music")

    @Test
    fun anAppKeepsItsNumberAndNeverShowsItsName() {
        val bank = LogNames.app("com.example.bank")
        val music = LogNames.app("org.example.music")
        assertTrue(bank.matches(Regex("app \\d+")))
        assertNotEquals(bank, music)
        assertEquals(bank, LogNames.app("com.example.bank"))
    }

    @Test
    fun velaKeepsItsName() {
        assertEquals("Vela", LogNames.app("app.vela"))
        assertEquals("Vela test", LogNames.app("app.vela.dev"))
    }

    @Test
    fun hidesAppsInAndroidsOwnLines() {
        assertEquals(
            "E MediaBrowser: onConnectFailed for ComponentInfo{[app]}",
            LogNames.hide("E MediaBrowser: onConnectFailed for ComponentInfo{org.example.music/org.example.music.PlayerService}", packages),
        )
        // The service can be a library's class, or a short name.
        assertEquals("bind [app] failed", LogNames.hide("bind org.example.music/androidx.media3.Player failed", packages))
        assertEquals("bind [app] failed", LogNames.hide("bind org.example.music/.Player failed", packages))
        assertEquals(
            "W ResourcesManager: /data/app/~~aB3==/[app]-xY9==/base.apk",
            LogNames.hide("W ResourcesManager: /data/app/~~aB3==/com.example.bank-xY9==/base.apk", packages),
        )
        assertEquals("    at [app](Unknown Source:12)", LogNames.hide("    at com.example.bank.Login\$1.run(Unknown Source:12)", packages))
    }

    @Test
    fun leavesOtherLinesAlone() {
        for (line in listOf(
            "12-22 08:14:03.120  4711  4730 I rustauto: video stats (5s): send_rate=23.9 fps",
            "    at ca.gureet.rustauto.VideoEncoder.drain(VideoEncoder.kt:330)",
            "bound to app.vela/.car.VelaCarAppService",
            // Only a whole name counts.
            "com.example.banking and com.example",
        )) {
            assertEquals(line, LogNames.hide(line, packages))
        }
    }

    @Test
    fun androidRustautoAndVelaArentPrivate() {
        val own = "ca.gureet.rustauto"
        for (name in listOf(own, "app.vela", "android", "com.android.systemui")) assertFalse(name, LogNames.isPrivate(name, own))
        for (name in listOf("com.example.bank", "com.google.android.youtube")) assertTrue(name, LogNames.isPrivate(name, own))
    }
}
