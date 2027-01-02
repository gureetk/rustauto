package ca.gureet.rustauto.launcher

import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherEntryTest {
    private val phone = LauncherEntry.Phone("Phone")
    private val carScreen = LauncherEntry.CarScreen("Car screen")
    private val molly = LauncherEntry.MessagingApp("im.molly.app", "Molly")
    private val whatsApp = LauncherEntry.MessagingApp("com.whatsapp", "WhatsApp")
    private val spotify = LauncherEntry.MediaApp("com.spotify.music", "Spotify")

    @Test
    fun messagingAppsComeAfterThePhoneAndBeforeTheMediaApps() {
        val list = LauncherEntry.list(
            car = emptyList(),
            phone = phone,
            messaging = listOf(molly, whatsApp),
            media = listOf(spotify),
            muted = emptySet(),
            carScreen = carScreen,
        )
        assertEquals(listOf(phone, molly, whatsApp, spotify, carScreen), list)
    }

    @Test
    fun appsTurnedOffInTheSettingsHaveNoTile() {
        val list = LauncherEntry.list(emptyList(), null, listOf(molly, whatsApp), emptyList(), setOf("com.whatsapp"), carScreen)
        assertEquals(listOf(molly, carScreen), list)
    }

    @Test
    fun aMediaAppThatAlsoMessagesKeepsOnlyItsMediaTile() {
        val both = LauncherEntry.MessagingApp(spotify.packageName, spotify.label)
        val list = LauncherEntry.list(emptyList(), phone, listOf(both, molly), listOf(spotify), emptySet(), carScreen)
        assertEquals(listOf(phone, molly, spotify, carScreen), list)
    }
}
