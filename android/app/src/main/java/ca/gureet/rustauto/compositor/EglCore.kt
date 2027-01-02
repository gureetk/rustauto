package ca.gureet.rustauto.compositor

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.view.Surface

/**
 * One EGL display, config and OpenGL ES 2 context, plus a 1x1 pbuffer so the
 * context can be made current when no encoder surface exists.
 *
 * The config is recordable (`EGL_RECORDABLE_ANDROID`), so window surfaces
 * made from a `MediaCodec` input surface work. Use from one thread only.
 */
internal class EglCore {
    private val display: EGLDisplay
    private val config: EGLConfig
    private val context: EGLContext
    private val pbuffer: EGLSurface
    private var released = false

    init {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (dpy == EGL14.EGL_NO_DISPLAY) throw GlException("eglGetDisplay failed")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(dpy, version, 0, version, 1)) {
            throw GlException("eglInitialize failed: ${eglErrorString()}")
        }
        display = dpy

        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(dpy, attribs, 0, configs, 0, 1, count, 0) || count[0] < 1) {
            EGL14.eglTerminate(dpy)
            throw GlException("no recordable RGBA8888 EGL config: ${eglErrorString()}")
        }
        config = configs[0] ?: throw GlException("eglChooseConfig returned null")

        val ctx = EGL14.eglCreateContext(
            dpy,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
        if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) {
            EGL14.eglTerminate(dpy)
            throw GlException("eglCreateContext failed: ${eglErrorString()}")
        }
        context = ctx

        val pb = EGL14.eglCreatePbufferSurface(
            dpy,
            config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
            0,
        )
        if (pb == null || pb == EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroyContext(dpy, ctx)
            EGL14.eglTerminate(dpy)
            throw GlException("eglCreatePbufferSurface failed: ${eglErrorString()}")
        }
        pbuffer = pb
        makeCurrentIdle()
    }

    /** Wraps an encoder input [surface] so the compositor can draw into it. */
    fun createWindowSurface(surface: Surface): EGLSurface {
        val eglSurface = EGL14.eglCreateWindowSurface(
            display,
            config,
            surface,
            intArrayOf(EGL14.EGL_NONE),
            0,
        )
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            throw GlException("eglCreateWindowSurface failed: ${eglErrorString()}")
        }
        return eglSurface
    }

    fun makeCurrent(surface: EGLSurface) {
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            throw GlException("eglMakeCurrent failed: ${eglErrorString()}")
        }
    }

    /** Makes the context current without a window, e.g. to set up or free GL objects. */
    fun makeCurrentIdle() = makeCurrent(pbuffer)

    /** Sets the timestamp `MediaCodec` gives the next frame posted to [surface]. */
    fun setPresentationTime(surface: EGLSurface, nanos: Long) {
        EGLExt.eglPresentationTimeANDROID(display, surface, nanos)
    }

    /**
     * Makes [swapBuffers] on the current window surface replace a frame
     * nobody has taken yet instead of waiting for it to be taken.
     */
    fun dontWaitForConsumer() {
        if (!EGL14.eglSwapInterval(display, 0)) throw GlException("eglSwapInterval failed: ${eglErrorString()}")
    }

    /** Posts the frame drawn into [surface]. Returns false if EGL refused it. */
    fun swapBuffers(surface: EGLSurface): Boolean = EGL14.eglSwapBuffers(display, surface)

    fun destroySurface(surface: EGLSurface) {
        if (EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) == surface) {
            makeCurrentIdle()
        }
        EGL14.eglDestroySurface(display, surface)
    }

    fun release() {
        if (released) return
        released = true
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, pbuffer)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
    }

    companion object {
        /** From `EGL_ANDROID_recordable`; not exposed by `EGLExt`. */
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        fun eglErrorString(): String = "0x" + Integer.toHexString(EGL14.eglGetError())
    }
}

/** An EGL or GL call failed. */
class GlException(message: String) : RuntimeException(message)
