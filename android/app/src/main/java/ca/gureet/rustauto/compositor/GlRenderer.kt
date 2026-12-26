package ca.gureet.rustauto.compositor

import android.opengl.GLES11Ext
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Draws external (`SurfaceTexture`) textures as rectangles into the current
 * frame, with premultiplied-alpha blending so upper layers can be partly
 * transparent, and faded by a whole-layer opacity for transitions. Create,
 * use and [release] on the GL thread.
 */
class GlRenderer internal constructor() {
    private val program: Int
    private val aPosition: Int
    private val aTexCoord: Int
    private val uTexMatrix: Int
    private val uTexture: Int
    private val uAlpha: Int
    private val vertices: FloatBuffer = floatBuffer(8)
    private val texCoords: FloatBuffer = floatBuffer(8).apply {
        // Triangle strip: bottom left, bottom right, top left, top right.
        put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)).position(0)
    }
    /** A [RoundedRect]'s corners in the frame and in the texture. */
    private val fanVertices: FloatBuffer = floatBuffer(RoundedRect.FAN_POINTS * 2)
    private val fanTexCoords: FloatBuffer = floatBuffer(RoundedRect.FAN_POINTS * 2)
    private var frameWidth = 1
    private var frameHeight = 1

    init {
        program = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTexture = GLES20.glGetUniformLocation(program, "sTexture")
        uAlpha = GLES20.glGetUniformLocation(program, "uAlpha")
    }

    /** Starts a [width] x [height] frame cleared to opaque black. */
    internal fun beginFrame(width: Int, height: Int) {
        frameWidth = width.coerceAtLeast(1)
        frameHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, frameWidth, frameHeight)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }

    /**
     * Draws external texture [texture] into [dest] (video pixels, origin top
     * left), mapping texture coordinates through [texMatrix] from
     * `SurfaceTexture.getTransformMatrix`, at [alpha] opacity (0 to 1).
     */
    fun drawExternal(texture: Int, texMatrix: FloatArray, dest: PixelRect, alpha: Float = 1f) {
        val x0 = dest.left * 2f / frameWidth - 1f
        val x1 = dest.right * 2f / frameWidth - 1f
        val yTop = 1f - dest.top * 2f / frameHeight
        val yBottom = 1f - dest.bottom * 2f / frameHeight
        vertices.position(0)
        vertices.put(x0).put(yBottom).put(x1).put(yBottom).put(x0).put(yTop).put(x1).put(yTop)
        vertices.position(0)
        draw(texture, texMatrix, alpha, vertices, texCoords, GLES20.GL_TRIANGLE_STRIP, 4)
    }

    /**
     * As above, but only the part of the texture inside [fan]
     * ([RoundedRect.fan]); [dest] is still where all of it would go.
     */
    fun drawExternal(texture: Int, texMatrix: FloatArray, dest: PixelRect, alpha: Float, fan: FloatArray) {
        fanVertices.position(0)
        fanTexCoords.position(0)
        for (i in fan.indices step 2) {
            val x = fan[i]
            val y = fan[i + 1]
            fanVertices.put((dest.left + x * dest.width) * 2f / frameWidth - 1f)
            fanVertices.put(1f - (dest.top + y * dest.height) * 2f / frameHeight)
            // Texture coordinates start at the bottom left.
            fanTexCoords.put(x).put(1f - y)
        }
        fanVertices.position(0)
        fanTexCoords.position(0)
        draw(texture, texMatrix, alpha, fanVertices, fanTexCoords, GLES20.GL_TRIANGLE_FAN, fan.size / 2)
    }

    private fun draw(
        texture: Int,
        texMatrix: FloatArray,
        alpha: Float,
        positions: FloatBuffer,
        coords: FloatBuffer,
        shape: Int,
        count: Int,
    ) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniform1i(uTexture, 0)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform1f(uAlpha, alpha.coerceIn(0f, 1f))
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, positions)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, coords)
        GLES20.glDrawArrays(shape, 0, count)
        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    internal fun release() {
        GLES20.glDeleteProgram(program)
    }

    companion object {
        private const val VERTEX_SHADER = """
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            uniform float uAlpha;
            void main() {
                // Premultiplied, so the whole colour scales with the opacity.
                gl_FragColor = texture2D(sTexture, vTexCoord) * uAlpha;
            }
        """

        /** A new texture name for `SurfaceTexture.attachToGLContext`. */
        internal fun newExternalTexture(): Int {
            val names = IntArray(1)
            GLES20.glGenTextures(1, names, 0)
            if (names[0] == 0) throw GlException("glGenTextures failed: 0x${Integer.toHexString(GLES20.glGetError())}")
            return names[0]
        }

        private fun floatBuffer(count: Int): FloatBuffer =
            ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

        private fun linkProgram(vertexSource: String, fragmentSource: String): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
            val program = GLES20.glCreateProgram()
            if (program == 0) throw GlException("glCreateProgram failed")
            GLES20.glAttachShader(program, vs)
            GLES20.glAttachShader(program, fs)
            GLES20.glLinkProgram(program)
            val status = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            if (status[0] != GLES20.GL_TRUE) {
                val log = GLES20.glGetProgramInfoLog(program)
                GLES20.glDeleteProgram(program)
                throw GlException("program link failed: $log")
            }
            return program
        }

        private fun compileShader(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            if (shader == 0) throw GlException("glCreateShader($type) failed")
            GLES20.glShaderSource(shader, source.trimIndent())
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] != GLES20.GL_TRUE) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                throw GlException("shader compile failed: $log")
            }
            return shader
        }
    }
}
