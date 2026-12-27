package ca.gureet.rustauto

import java.nio.ByteBuffer

/**
 * Thin JNI surface backed by `crates/aap-jni` (`librustauto.so`).
 */
object RustAuto {
    init {
        System.loadLibrary("rustauto")
    }

    external fun nativeInit()

    /**
     * When the certificate imported as [label] expires, in seconds since the
     * Unix epoch, or `Long.MIN_VALUE` if nothing was imported under that name.
     */
    external fun nativeCertificateNotAfter(label: String): Long

    /**
     * Imports and validates a PEM certificate chain and matching private key.
     *
     * @return `null` on success, or a human-readable error message on failure.
     */
    external fun nativeImportIdentity(cert: ByteArray, key: ByteArray, label: String): String?

    /**
     * Waits for Google's Desktop Head Unit on the abstract socket `rustauto`,
     * which only `adb` can connect to (`adb forward tcp:5277
     * localabstract:rustauto`), and runs an AAP session with it. With
     * [wheelKeys] it asks the head unit for its steering wheel's media and
     * call keys ([RustAutoCallback.onKey]). With [driverDisplay] it uses the
     * screen behind the steering wheel too, if there is one
     * ([RustAutoCallback.onDriverDisplayStarted]).
     *
     * @return opaque non-zero handle on success, or `0` on failure.
     */
    external fun nativeStartDesk(wheelKeys: Boolean, driverDisplay: Boolean, cars: String, callback: RustAutoCallback): Long

    /**
     * Takes sole ownership of a detached USB accessory `fd` obtained from
     * `ParcelFileDescriptor.detachFd()`. Rust reads it until the accessory is
     * unplugged and then closes it, exactly once. Until then sessions run on
     * it one after another ([nativeStartUsb]). See [UsbConnection].
     */
    external fun nativeOpenUsb(fd: Int)

    /** Whether the accessory of the last [nativeOpenUsb] is still plugged in. */
    external fun nativeIsUsbOpen(): Boolean

    /**
     * Runs an AAP session on the USB connection of [nativeOpenUsb]. If one
     * ran on it before, this one waits for the head unit to start over.
     * [wheelKeys] and [driverDisplay] as for [nativeStartDesk].
     *
     * @return opaque non-zero handle on success, or `0` on failure. Either
     * way the connection stays open.
     */
    external fun nativeStartUsb(wheelKeys: Boolean, driverDisplay: Boolean, cars: String, callback: RustAutoCallback): Long

    /**
     * Copies one encoded H.264 or H.265 access unit (or codec config) once out of a
     * direct `MediaCodec` output `ByteBuffer` and queues it onto the session,
     * for the main screen or, with [driverDisplay], the one behind the wheel.
     *
     * @return `0` on success, non-zero if the session is closed or arguments are invalid.
     */
    external fun nativeSubmitVideo(
        handle: Long,
        driverDisplay: Boolean,
        buffer: ByteBuffer,
        offset: Int,
        size: Int,
        ptsUs: Long,
        codecConfig: Boolean,
    ): Int

    /** Triggers graceful local shutdown on a live session handle. Non-blocking. */
    external fun nativeStop(handle: Long)

    /**
     * Tells the head unit that the phone navigates ([claimed]), and whether a
     * [route] is running. Claiming may stop a route in the car's own maps.
     * Kept until the session is ready. Same threading rules as [nativeStop].
     */
    external fun nativeSetNavigation(handle: Long, claimed: Boolean, route: Boolean)

    /**
     * Tells the head unit the next turn, for a driver display that draws it
     * itself; -1 and an empty road are values that aren't known. It's sent
     * again and again while [nativeSetNavigation] claims a route. Same threading rules as
     * [nativeStop].
     */
    external fun nativeSetTurn(
        handle: Long,
        maneuver: Int,
        exitNumber: Int,
        exitAngle: Int,
        road: String,
        cue: String,
        currentRoad: String,
        meters: Int,
        displayValue: String,
        displayUnit: Int,
        seconds: Long,
    )

    /**
     * Sets the end of the route, which goes with the next turn; -1 and an
     * empty text are values that aren't known. Same threading rules as
     * [nativeStop].
     */
    external fun nativeSetArrival(
        handle: Long,
        place: String,
        meters: Int,
        displayValue: String,
        displayUnit: Int,
        seconds: Long,
        clock: String,
    )

    /** The end of the route isn't known. Same threading rules as [nativeStop]. */
    external fun nativeClearArrival(handle: Long)

    /** Tells the head unit that there's no turn to show. Same threading rules as [nativeStop]. */
    external fun nativeClearTurn(handle: Long)

    /**
     * Asks the head unit to show its own screen (the "exit" button on the
     * rail). The session stays connected; the car's Android Auto icon brings
     * it back. Same threading rules as [nativeStop].
     */
    external fun nativeExitToCar(handle: Long)

    /**
     * Asks the head unit to show rustauto again instead of its own screen.
     * If it agrees, [RustAutoCallback.onVideoStarted] follows. Ignored while
     * it's already showing rustauto. Same threading rules as [nativeStop].
     */
    external fun nativeReturnFromCar(handle: Long)

    /**
     * Gets the picture back on a car screen that's stuck. Stops the video
     * stream and starts it again: [RustAutoCallback.onVideoPaused] comes at
     * once, then [RustAutoCallback.onVideoStarted] about half a second later.
     * While the head unit is showing its own screen, asks for it back like
     * [nativeReturnFromCar]. The session stays connected. Same threading
     * rules as [nativeStop].
     */
    external fun nativeRestartVideo(handle: Long)

    /**
     * Restarts one stream like [nativeRestartVideo] because its encoder
     * failed. Never asks for the car's screen: while the head unit shows its
     * own, such as a camera, this does nothing. The driver display isn't
     * reported as paused in between. Same threading rules as [nativeStop].
     */
    external fun nativeRecoverVideo(handle: Long, driverDisplay: Boolean)

    /**
     * Frees the native handle exactly once. Callers must ensure no concurrent
     * [nativeSubmitVideo] or [nativeStop] call is in flight for [handle].
     */
    external fun nativeRelease(handle: Long)
}
