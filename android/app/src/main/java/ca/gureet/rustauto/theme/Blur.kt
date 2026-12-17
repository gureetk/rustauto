package ca.gureet.rustauto.theme

import kotlin.math.roundToInt

/**
 * The maths behind the music widgets' blurred album art, on ARGB pixels.
 * The art is shrunk to a few dozen pixels first, so this is cheap and runs
 * once per track.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
object Blur {
    /**
     * Blurs [pixels] ([width] x [height], ARGB) in place with [passes] box
     * blurs of [radius], which together look like a Gaussian. Edges repeat
     * the outermost pixel.
     */
    fun boxBlur(pixels: IntArray, width: Int, height: Int, radius: Int, passes: Int = 3) {
        if (width <= 0 || height <= 0 || radius <= 0 || pixels.size < width * height) return
        val scratch = IntArray(width * height)
        repeat(passes) {
            blurLine(pixels, scratch, width, height, radius, horizontal = true)
            blurLine(scratch, pixels, width, height, radius, horizontal = false)
        }
    }

    /** One box blur along rows ([horizontal]) or columns, from [src] into [dst]. */
    private fun blurLine(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int, horizontal: Boolean) {
        val lines = if (horizontal) height else width
        val length = if (horizontal) width else height
        val window = 2 * radius + 1
        for (line in 0 until lines) {
            fun at(i: Int): Int {
                val clamped = i.coerceIn(0, length - 1)
                return if (horizontal) src[line * width + clamped] else src[clamped * width + line]
            }
            var a = 0
            var r = 0
            var g = 0
            var b = 0
            for (i in -radius..radius) {
                val p = at(i)
                a += p ushr 24
                r += (p shr 16) and 0xFF
                g += (p shr 8) and 0xFF
                b += p and 0xFF
            }
            for (i in 0 until length) {
                val out = ((a / window) shl 24) or ((r / window) shl 16) or ((g / window) shl 8) or (b / window)
                if (horizontal) dst[line * width + i] = out else dst[i * width + line] = out
                val leaving = at(i - radius)
                val entering = at(i + radius + 1)
                a += (entering ushr 24) - (leaving ushr 24)
                r += ((entering shr 16) and 0xFF) - ((leaving shr 16) and 0xFF)
                g += ((entering shr 8) and 0xFF) - ((leaving shr 8) and 0xFF)
                b += (entering and 0xFF) - (leaving and 0xFF)
            }
        }
    }

    /** Scales each pixel's saturation by [amount] (1 keeps it, more is more colourful), in place. */
    fun saturate(pixels: IntArray, amount: Float) {
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val grey = 0.2126f * r + 0.7152f * g + 0.0722f * b
            fun channel(c: Int): Int = (grey + (c - grey) * amount).roundToInt().coerceIn(0, 255)
            pixels[i] = (p and 0xFF000000.toInt()) or (channel(r) shl 16) or (channel(g) shl 8) or channel(b)
        }
    }
}
