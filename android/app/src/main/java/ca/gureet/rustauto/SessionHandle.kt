package ca.gureet.rustauto

import ca.gureet.rustauto.carhost.CarArrival
import ca.gureet.rustauto.carhost.CarTurn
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
class SessionHandle(initialHandle: Long = 0L) {
    private val lock = ReentrantReadWriteLock()
    private var rawHandle: Long = initialHandle

    val isOpen: Boolean
        get() = lock.read { rawHandle != 0L }

    fun submitVideo(
        stream: VideoStream,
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
        RustAuto.nativeSubmitVideo(
            handle,
            stream == VideoStream.DRIVER_DISPLAY,
            buffer,
            offset,
            size,
            ptsUs,
            codecConfig,
        )
    }

    fun stop() {
        lock.read {
            val handle = rawHandle
            if (handle != 0L) {
                RustAuto.nativeStop(handle)
            }
        }
    }

    /** Tells the car whether the phone navigates; see [RustAuto.nativeSetNavigation]. */
    fun setNavigation(claimed: Boolean, route: Boolean) {
        lock.read {
            val handle = rawHandle
            if (handle != 0L) {
                RustAuto.nativeSetNavigation(handle, claimed, route)
            }
        }
    }

    /** Tells the car the next turn, or that there's none; see [RustAuto.nativeSetTurn]. */
    fun setTurn(turn: CarTurn?) {
        lock.read {
            val handle = rawHandle
            if (handle == 0L) return
            // The turn goes out as soon as it's set, so what goes with it is set first.
            setArrival(handle, turn?.arrival)
            if (turn == null) {
                RustAuto.nativeClearTurn(handle)
            } else {
                RustAuto.nativeSetTurn(
                    handle,
                    turn.maneuver,
                    turn.exitNumber ?: -1,
                    turn.exitAngle ?: -1,
                    turn.road,
                    turn.cue,
                    turn.currentRoad.orEmpty(),
                    turn.distance.meters,
                    turn.distance.number,
                    turn.distance.unit.code,
                    turn.seconds ?: -1L,
                )
            }
        }
    }

    private fun setArrival(handle: Long, arrival: CarArrival?) {
        if (arrival == null) {
            RustAuto.nativeClearArrival(handle)
        } else {
            RustAuto.nativeSetArrival(
                handle,
                arrival.place,
                arrival.distance?.meters ?: -1,
                arrival.distance?.number.orEmpty(),
                arrival.distance?.unit?.code ?: 0,
                arrival.seconds ?: -1L,
                arrival.clock.orEmpty(),
            )
        }
    }

    /** Shows the car's own screen; see [RustAuto.nativeExitToCar]. */
    fun exitToCar() {
        lock.read {
            val handle = rawHandle
            if (handle != 0L) {
                RustAuto.nativeExitToCar(handle)
            }
        }
    }

    /** Asks the car to show rustauto again; see [RustAuto.nativeReturnFromCar]. */
    fun returnFromCar() {
        lock.read {
            val handle = rawHandle
            if (handle != 0L) {
                RustAuto.nativeReturnFromCar(handle)
            }
        }
    }

    /** Restarts the video stream, or asks for the car's screen; see [RustAuto.nativeRestartVideo]. */
    fun restartVideo() {
        lock.read {
            val handle = rawHandle
            if (handle != 0L) {
                RustAuto.nativeRestartVideo(handle)
            }
        }
    }

    /** Restarts [stream] because its encoder failed; see [RustAuto.nativeRecoverVideo]. */
    fun recoverVideo(stream: VideoStream) {
        lock.read {
            val handle = rawHandle
            if (handle != 0L) {
                RustAuto.nativeRecoverVideo(handle, stream == VideoStream.DRIVER_DISPLAY)
            }
        }
    }

    /**
     * Sets the native handle once `nativeStartDesk`/`nativeStartUsb` returns.
     *
     * The handle object (and the callback that uses it) must exist before the
     * native start call, because Rust can deliver callbacks before that call
     * returns. Until this runs, [submitVideo] reports the session as closed.
     */
    fun attach(handle: Long) {
        lock.write {
            check(rawHandle == 0L) { "SessionHandle already attached" }
            rawHandle = handle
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
