package ca.gureet.rustauto

import java.nio.ByteBuffer

/**
 * What the encoder makes, as the head unit asked: H.264, or H.265 for newer
 * head units. Has no Android dependencies.
 *
 * [firstParameterSet] is the NAL unit type that opens the codec config: the
 * SPS of H.264, the VPS of H.265.
 */
enum class VideoCodec(val label: String, private val firstParameterSet: Int) {
    H264("H.264", 7),
    H265("H.265", 32),
    ;

    /** Whether `buffer[offset, offset + size)` begins with the codec config (its parameter sets). */
    fun startsWithConfig(buffer: ByteBuffer, offset: Int, size: Int): Boolean =
        firstNalType(buffer, offset, size) == firstParameterSet

    /** The NAL unit type in the first byte of a NAL unit's header. */
    private fun nalType(header: Byte): Int = when (this) {
        H264 -> header.toInt() and 0x1F
        H265 -> (header.toInt() shr 1) and 0x3F
    }

    /**
     * Returns the NAL unit type of the first Annex B NAL in
     * `buffer[offset, offset + size)`, or -1 if no start code is found.
     * Reads by absolute index, so the buffer's position is unchanged.
     */
    fun firstNalType(buffer: ByteBuffer, offset: Int, size: Int): Int {
        val end = minOf(offset + size, buffer.limit())
        var i = maxOf(offset, 0)
        while (i + 3 < end) {
            if (buffer.get(i) == 0.toByte() && buffer.get(i + 1) == 0.toByte()) {
                if (buffer.get(i + 2) == 1.toByte()) {
                    return nalType(buffer.get(i + 3))
                }
                if (buffer.get(i + 2) == 0.toByte() && i + 4 < end &&
                    buffer.get(i + 3) == 1.toByte()
                ) {
                    return nalType(buffer.get(i + 4))
                }
            }
            i += 1
        }
        return -1
    }
}
