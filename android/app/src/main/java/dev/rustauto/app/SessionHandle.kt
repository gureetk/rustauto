package dev.rustauto.app

import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Thread-safe owner of one native `SessionHost` handle.
 *
 * Uses a read-write lock so concurrent [submitVideo] (encoder drain thread) and
 * [stop] (main thread) calls can never race with [release] freeing the boxed
 * Rust host.
 */
class SessionHandle(initialHandle: Long) {
    private val lock = ReentrantReadWriteLock()
    private var rawHandle: Long = initialHandle

    val isOpen: Boolean
        get() = lock.read { rawHandle != 0L }

    fun submitVideo(
        buffer: ByteBuffer,
        offset: Int,
        size: Int,
        ptsUs: Long,
        codecConfig: Boolean,
    ): Int = lock.read {
        val handle = rawHandle
        if (handle == 0L) {
            return 1
        }
        RustAuto.nativeSubmitVideo(handle, buffer, offset, size, ptsUs, codecConfig)
    }

    fun stop() {
        lock.read {
            val handle = rawHandle
            if (handle != 0L) {
                RustAuto.nativeStop(handle)
            }
        }
    }

    fun release() {
        lock.write {
            val handle = rawHandle
            rawHandle = 0L
            if (handle != 0L) {
                RustAuto.nativeRelease(handle)
            }
        }
    }
}
