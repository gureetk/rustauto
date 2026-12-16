package ca.gureet.rustauto

import java.nio.ByteBuffer

/** Small H.264 Annex B helpers with no Android dependencies. */
object H264 {
    const val NAL_TYPE_SPS = 7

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
                    return buffer.get(i + 3).toInt() and 0x1F
                }
                if (buffer.get(i + 2) == 0.toByte() && i + 4 < end &&
                    buffer.get(i + 3) == 1.toByte()
                ) {
                    return buffer.get(i + 4).toInt() and 0x1F
                }
            }
            i += 1
        }
        return -1
    }
}
