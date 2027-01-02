package ca.gureet.rustauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoTuningTest {
    @Test
    fun startsAt24WithUnchangedFramesSkipped() {
        assertEquals(FrameRateLimit.FPS_24, VideoTuning().limit)
        assertTrue(VideoTuning().skipUnchanged)
    }

    @Test
    fun neverSendsMoreThanTheHeadUnitAskedFor() {
        fun fps(limit: FrameRateLimit, carFps: Int) = VideoTuning(limit).fps(carFps)
        assertEquals(24, fps(FrameRateLimit.FPS_24, 30))
        assertEquals(30, fps(FrameRateLimit.FPS_30, 30))
        assertEquals(30, fps(FrameRateLimit.FPS_60, 30))

        assertEquals(24, fps(FrameRateLimit.FPS_24, 60))
        assertEquals(30, fps(FrameRateLimit.FPS_30, 60))
        assertEquals(60, fps(FrameRateLimit.FPS_60, 60))

        // Whatever a head unit answers, the rate stays usable.
        assertEquals(15, fps(FrameRateLimit.FPS_24, 15))
        assertEquals(1, fps(FrameRateLimit.FPS_24, 0))
    }

    @Test
    fun theLogSaysWhatIsSetAndWhatItComesTo() {
        assertEquals(
            "up to 24 fps (limit 24, the car asks for 30), unchanged pictures skipped",
            VideoTuning().describe(30),
        )
        assertEquals(
            "up to 30 fps (limit 60, the car asks for 30), unchanged pictures sent again",
            VideoTuning(FrameRateLimit.FPS_60, skipUnchanged = false).describe(30),
        )
    }
}
