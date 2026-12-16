package ca.gureet.rustauto

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class H264Test {
    private fun buf(vararg bytes: Int): ByteBuffer =
        ByteBuffer.wrap(ByteArray(bytes.size) { bytes[it].toByte() })

    @Test
    fun findsFirstNalTypeWithFourAndThreeByteStartCodes() {
        assertEquals(7, H264.firstNalType(buf(0, 0, 0, 1, 0x67, 0x42), 0, 6))
        assertEquals(5, H264.firstNalType(buf(0, 0, 1, 0x65, 0x88), 0, 5))
    }

    @Test
    fun respectsOffsetAndSize() {
        val b = buf(0, 0, 0, 1, 0x67, 0, 0, 0, 1, 0x65, 0x88)
        assertEquals(5, H264.firstNalType(b, 5, 6))
        assertEquals(-1, H264.firstNalType(b, 0, 3))
    }

    @Test
    fun returnsMinusOneWithoutStartCode() {
        assertEquals(-1, H264.firstNalType(buf(1, 2, 3, 4, 5), 0, 5))
        assertEquals(-1, H264.firstNalType(buf(), 0, 0))
    }
}
