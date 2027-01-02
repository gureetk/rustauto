package ca.gureet.rustauto

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pure-Kotlin credit-window pacer for pacing frame rendering BEFORE `MediaCodec`.
 *
 * Mirrors `crates/aap-desk/src/video_source.rs`'s credit accounting while
 * separating the two in-flight stages of a hardware encoder pipeline:
 *
 * - [drawnNotSubmitted]: frames already drawn onto the encoder's input Surface
 *   that have not yet been drained and submitted to Rust.
 * - [submittedNotReflected]: encoded buffers (frames or codec configs) already
 *   passed to `nativeSubmitVideo` whose credit consumption has not yet appeared
 *   as a decreased `onVideoWindow(available)` callback from Rust.
 *
 * `aap-core` consumes one credit for both codec config (`AV_MEDIA_INDICATION`)
 * and timestamped frames (`AV_MEDIA_WITH_TIMESTAMP_INDICATION`) because head
 * units ACK both. Separating [drawnNotSubmitted] and [submittedNotReflected]
 * ensures:
 *
 * 1. The draw thread never draws ahead of the head unit's `max_unacked` window.
 * 2. When `MediaCodec` emits a `BUFFER_FLAG_CODEC_CONFIG` buffer followed
 *    immediately by the first IDR frame (even when `max_unacked == 1`), the
 *    drain thread submits codec config first and waits for the ACK window
 *    before submitting the IDR frame, never dropping an encoded buffer.
 * 3. A hardware encoder that holds more input frames than the window allows
 *    before emitting its first output cannot deadlock the pipeline: if the head
 *    unit's window has room but every free credit is reserved by drawn frames
 *    still inside the encoder, and the encoder has produced nothing for
 *    [ENCODER_STALL_NANOS], one extra frame may be drawn (at most
 *    [MAX_ENCODER_OVERDRAW] beyond the window). Submission to Rust is still
 *    gated by the real window, so the head unit's `max_unacked` is never
 *    exceeded.
 *
 * [clock] returns monotonic nanoseconds; tests inject a fake clock.
 */
class VideoPacer(private val clock: () -> Long = System::nanoTime) {
    enum class SubmitPermit {
        /** A credit was reserved; caller must submit this buffer to Rust now. */
        READY,
        /** Timed out waiting for a credit while still streaming; caller should retry. */
        RETRY,
        /** Video is paused or session is closed; caller must stop submitting. */
        STOPPED,
    }

    data class Snapshot(
        val streaming: Boolean,
        val closed: Boolean,
        val fps: Int,
        val sessionWindow: Int,
        val drawnNotSubmitted: Int,
        val submittedNotReflected: Int,
        val effectiveDrawCredits: Int,
        val effectiveSubmitCredits: Int,
    )

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    private var streaming = false
    private var closed = false
    private var fps = DEFAULT_FPS
    private var sessionWindow = 0
    private var prevReportedWindow = 0
    private var drawnNotSubmitted = 0
    private var submittedNotReflected = 0
    private var lastProgressNanos = 0L

    fun onVideoStarted(maxUnacked: Int, fps: Int) {
        lock.withLock {
            if (closed) return
            val clampedWindow = maxUnacked.coerceAtLeast(1)
            this.streaming = true
            this.fps = fps.coerceAtLeast(1)
            this.sessionWindow = clampedWindow
            this.prevReportedWindow = clampedWindow
            this.drawnNotSubmitted = 0
            this.submittedNotReflected = 0
            this.lastProgressNanos = clock()
            changed.signalAll()
        }
    }

    /** Called by the drain thread for every buffer the encoder outputs. */
    fun onEncoderOutput() {
        lock.withLock {
            lastProgressNanos = clock()
        }
    }

    /**
     * Returns `true` if [tryReserveDraw] would succeed now: either a window
     * credit is free, or the encoder-stall allowance applies.
     */
    fun canDraw(): Boolean = lock.withLock { canDrawLocked(clock()) }

    fun onVideoPaused() {
        lock.withLock {
            streaming = false
            sessionWindow = 0
            prevReportedWindow = 0
            drawnNotSubmitted = 0
            submittedNotReflected = 0
            changed.signalAll()
        }
    }

    fun onVideoWindow(available: Int) {
        lock.withLock {
            if (!streaming || closed) return
            val clamped = available.coerceAtLeast(0)
            if (clamped < prevReportedWindow) {
                val consumed = prevReportedWindow - clamped
                submittedNotReflected = (submittedNotReflected - consumed).coerceAtLeast(0)
            }
            prevReportedWindow = clamped
            sessionWindow = clamped
            changed.signalAll()
        }
    }

    fun onFrameRejected() {
        lock.withLock {
            submittedNotReflected = (submittedNotReflected - 1).coerceAtLeast(0)
            changed.signalAll()
        }
    }

    fun onClosed() {
        lock.withLock {
            closed = true
            streaming = false
            changed.signalAll()
        }
    }

    fun signalWake() {
        lock.withLock {
            changed.signalAll()
        }
    }

    fun isClosed(): Boolean = lock.withLock { closed }

    fun isStreaming(): Boolean = lock.withLock { streaming && !closed }

    fun effectiveDrawCredits(): Int = lock.withLock { effectiveDrawCreditsLocked() }

    fun effectiveSubmitCredits(): Int = lock.withLock { effectiveSubmitCreditsLocked() }

    fun snapshot(): Snapshot = lock.withLock {
        Snapshot(
            streaming = streaming,
            closed = closed,
            fps = fps,
            sessionWindow = sessionWindow,
            drawnNotSubmitted = drawnNotSubmitted,
            submittedNotReflected = submittedNotReflected,
            effectiveDrawCredits = effectiveDrawCreditsLocked(),
            effectiveSubmitCredits = effectiveSubmitCreditsLocked(),
        )
    }

    /**
     * Attempts to reserve one credit before drawing a new frame onto the
     * encoder's input Surface. Returns `true` iff a credit was reserved.
     */
    fun tryReserveDraw(): Boolean = lock.withLock {
        val now = clock()
        if (!streaming || closed) {
            return false
        }
        if (effectiveDrawCreditsLocked() > 0) {
            // An empty encoder has nothing to output, however long ago the last
            // frame was (unchanged frames are left out): its time starts now.
            if (drawnNotSubmitted == 0) lastProgressNanos = now
            drawnNotSubmitted += 1
            return true
        }
        if (encoderStallOverdrawAllowedLocked(now)) {
            // Restart the stall timer so at most one extra frame is drawn per
            // stall period.
            lastProgressNanos = now
            drawnNotSubmitted += 1
            return true
        }
        false
    }

    /**
     * Releases a draw reservation if drawing failed before posting a frame to
     * the input Surface.
     */
    fun releaseUnusedDraw() {
        lock.withLock {
            drawnNotSubmitted = (drawnNotSubmitted - 1).coerceAtLeast(0)
            changed.signalAll()
        }
    }

    /**
     * Reserves a credit right before passing an encoded output buffer to
     * `nativeSubmitVideo`. Blocks until one is available, the stream
     * pauses/closes, or [timeoutMs] elapses.
     *
     * For regular frames (`codecConfig == false`), moves one reservation from
     * [drawnNotSubmitted] to [submittedNotReflected]. For codec config buffers
     * (`codecConfig == true`), accounts for the extra credit consumed by
     * `AV_MEDIA_INDICATION` without consuming the pending draw reservation for
     * the accompanying IDR frame.
     */
    fun awaitSubmitPermit(
        codecConfig: Boolean,
        timeoutMs: Long = 50L,
        abortCheck: () -> Boolean = { false },
    ): SubmitPermit {
        lock.withLock {
            var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
            while (true) {
                if (closed || !streaming || abortCheck()) {
                    return SubmitPermit.STOPPED
                }
                if (effectiveSubmitCreditsLocked() > 0) {
                    if (!codecConfig) {
                        drawnNotSubmitted = (drawnNotSubmitted - 1).coerceAtLeast(0)
                    }
                    submittedNotReflected += 1
                    changed.signalAll()
                    return SubmitPermit.READY
                }
                if (remainingNanos <= 0L) {
                    return SubmitPermit.RETRY
                }
                remainingNanos = try {
                    changed.awaitNanos(remainingNanos)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return SubmitPermit.STOPPED
                }
            }
        }
    }

    /**
     * Blocks up to [timeoutNanos] until either a draw credit becomes available,
     * the stream closes, or [wakeCondition] returns `true`.
     */
    fun awaitDrawOrWake(
        timeoutNanos: Long,
        wakeCondition: () -> Boolean = { false },
    ) {
        lock.withLock {
            if (closed || wakeCondition() || (streaming && effectiveDrawCreditsLocked() > 0)) {
                return
            }
            try {
                if (timeoutNanos > 0L) {
                    changed.awaitNanos(timeoutNanos)
                } else {
                    changed.await()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /**
     * Blocks up to [timeoutNanos] while there's nothing to draw into, until
     * the session closes, [wakeCondition] returns `true` or something changes.
     * Free credits don't end the wait, unlike in [awaitDrawOrWake].
     */
    fun awaitWake(timeoutNanos: Long, wakeCondition: () -> Boolean) {
        lock.withLock {
            if (closed || wakeCondition()) return
            try {
                changed.awaitNanos(timeoutNanos)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /**
     * Sleeps up to [waitNanos] while pacing to the target FPS, waking early if
     * the stream pauses/closes or [wakeCondition] becomes `true`.
     */
    fun sleepPacing(
        waitNanos: Long,
        wakeCondition: () -> Boolean = { false },
    ) {
        if (waitNanos <= 0L) return
        lock.withLock {
            var remaining = waitNanos
            while (remaining > 0L) {
                if (closed || !streaming || wakeCondition()) {
                    return
                }
                remaining = try {
                    changed.awaitNanos(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    private fun canDrawLocked(now: Long): Boolean {
        if (!streaming || closed) return false
        return effectiveDrawCreditsLocked() > 0 || encoderStallOverdrawAllowedLocked(now)
    }

    private fun encoderStallOverdrawAllowedLocked(now: Long): Boolean {
        val submitCredits = effectiveSubmitCreditsLocked()
        return submitCredits > 0 &&
            drawnNotSubmitted > 0 &&
            drawnNotSubmitted < submitCredits + MAX_ENCODER_OVERDRAW &&
            now - lastProgressNanos >= ENCODER_STALL_NANOS
    }

    private fun effectiveDrawCreditsLocked(): Int {
        if (!streaming || closed) return 0
        return (sessionWindow - submittedNotReflected - drawnNotSubmitted).coerceAtLeast(0)
    }

    private fun effectiveSubmitCreditsLocked(): Int {
        if (!streaming || closed) return 0
        return (sessionWindow - submittedNotReflected).coerceAtLeast(0)
    }

    companion object {
        const val DEFAULT_FPS = 30

        /** No encoder output for this long, with window room free, counts as a stall. */
        const val ENCODER_STALL_NANOS = 100_000_000L

        /** Most frames that may sit in the encoder beyond the free window. */
        const val MAX_ENCODER_OVERDRAW = 3
    }
}
