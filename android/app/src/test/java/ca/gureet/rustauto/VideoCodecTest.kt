package ca.gureet.rustauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class VideoCodecTest {
    private fun buf(vararg bytes: Int): ByteBuffer =
        ByteBuffer.wrap(ByteArray(bytes.size) { bytes[it].toByte() })

    @Test
    fun findsFirstNalTypeWithFourAndThreeByteStartCodes() {
        assertEquals(7, VideoCodec.H264.firstNalType(buf(0, 0, 0, 1, 0x67, 0x42), 0, 6))
        assertEquals(5, VideoCodec.H264.firstNalType(buf(0, 0, 1, 0x65, 0x88), 0, 5))
    }

    @Test
    fun respectsOffsetAndSize() {
        val b = buf(0, 0, 0, 1, 0x67, 0, 0, 0, 1, 0x65, 0x88)
        assertEquals(5, VideoCodec.H264.firstNalType(b, 5, 6))
        assertEquals(-1, VideoCodec.H264.firstNalType(b, 0, 3))
    }

    @Test
    fun returnsMinusOneWithoutStartCode() {
        assertEquals(-1, VideoCodec.H264.firstNalType(buf(1, 2, 3, 4, 5), 0, 5))
        assertEquals(-1, VideoCodec.H264.firstNalType(buf(), 0, 0))
    }

    @Test
    fun readsH265NalTypes() {
        // VPS, SPS and an IDR picture (IDR_W_RADL).
        assertEquals(32, VideoCodec.H265.firstNalType(buf(0, 0, 0, 1, 0x40, 0x01), 0, 6))
        assertEquals(33, VideoCodec.H265.firstNalType(buf(0, 0, 1, 0x42, 0x01), 0, 5))
        assertEquals(19, VideoCodec.H265.firstNalType(buf(0, 0, 0, 1, 0x26, 0x01), 0, 6))
    }

    @Test
    fun tellsAKeyframeWithItsConfigFromOneWithout() {
        assertTrue(VideoCodec.H264.startsWithConfig(buf(0, 0, 0, 1, 0x67, 0x42), 0, 6))
        assertFalse(VideoCodec.H264.startsWithConfig(buf(0, 0, 0, 1, 0x65, 0x88), 0, 6))
        assertTrue(VideoCodec.H265.startsWithConfig(buf(0, 0, 0, 1, 0x40, 0x01), 0, 6))
        assertFalse(VideoCodec.H265.startsWithConfig(buf(0, 0, 0, 1, 0x26, 0x01), 0, 6))
    }
}
