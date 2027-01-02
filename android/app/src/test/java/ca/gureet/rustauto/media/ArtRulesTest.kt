package ca.gureet.rustauto.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtRulesTest {
    private fun source(scheme: String?, authority: String? = null) = ArtSource.of(scheme, authority, "ca.gureet.rustauto")

    @Test
    fun picturesComeFromTheWebOrOtherAppsProviders() {
        assertEquals(ArtSource.WEB, source("https", "example.com"))
        assertEquals(ArtSource.WEB, source("HTTP", "example.com"))
        assertEquals(ArtSource.PROVIDER, source("content", "com.example.music.art"))
        assertEquals(ArtSource.PROVIDER, source("android.resource", "com.example.music"))
        assertEquals(ArtSource.PROVIDER, source("content", "0@com.example.music.art"))
    }

    @Test
    fun filesAndRustautosOwnContentAreRefused() {
        assertEquals(ArtSource.REFUSED, source("file", ""))
        assertEquals(ArtSource.REFUSED, source("content", "ca.gureet.rustauto.logs"))
        assertEquals(ArtSource.REFUSED, source("content", "0@ca.gureet.rustauto.logs"))
        assertEquals(ArtSource.REFUSED, source("android.resource", "ca.gureet.rustauto"))
        assertEquals(ArtSource.REFUSED, source("content", null))
        assertEquals(ArtSource.REFUSED, source("data", null))
        assertEquals(ArtSource.REFUSED, source(null, null))
        // Another app whose name only starts the same way.
        assertEquals(ArtSource.PROVIDER, source("content", "ca.gureet.rustautomatic.art"))
    }

    @Test
    fun aFailedPictureIsTriedAgainLessAndLessOften() {
        val retry = ArtRetry()
        assertFalse(retry.waiting("a", 0))
        val delays = mutableListOf<Long>()
        var now = 1_000L
        repeat(8) {
            retry.failed("a", now)
            val delay = retry.nextIn(listOf("a"), now)!!
            assertTrue(retry.waiting("a", now + delay - 1))
            assertFalse(retry.waiting("a", now + delay))
            delays += delay
            now += delay
        }
        assertEquals(listOf<Long>(5_000, 10_000, 20_000, 40_000, 80_000, 120_000, 120_000, 120_000), delays)
    }

    @Test
    fun theNextRetryIsTheFirstDueAndLoadingClearsIt() {
        val retry = ArtRetry()
        assertNull(retry.nextIn(listOf("a", "b"), 0))
        retry.failed("a", 0)
        retry.failed("b", 2_000)
        assertEquals(4_000L, retry.nextIn(listOf("a", "b", "c"), 1_000))
        assertEquals(6_000L, retry.nextIn(listOf("b"), 1_000))
        // Overdue is now, not in the past.
        assertEquals(0L, retry.nextIn(listOf("a"), 9_000))
        retry.loaded("a")
        assertEquals(6_000L, retry.nextIn(listOf("a", "b"), 1_000))
        // A picture that loaded starts over if it fails later.
        retry.failed("a", 10_000)
        assertEquals(5_000L, retry.nextIn(listOf("a"), 10_000))
    }
}
