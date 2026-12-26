package ca.gureet.rustauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VideoPacerTest {
    // A clock that never advances, so the encoder-stall allowance never fires
    // in tests that are not about it.
    private val frozenClock: () -> Long = { 0L }

    /** Whether a buffer may be submitted now, or as good as now. */
    private fun VideoPacer.reservesSubmit(codecConfig: Boolean): Boolean =
        awaitSubmitPermit(codecConfig, timeoutMs = 1L) == VideoPacer.SubmitPermit.READY

    @Test
    fun encoderStallAllowsOneExtraDrawPerStallPeriodWithoutExceedingSubmitWindow() {
        var now = 0L
        val pacer = VideoPacer { now }
        pacer.onVideoStarted(maxUnacked = 2, fps = 30)

        // Fill the window with draws; the encoder has produced nothing yet.
        assertTrue(pacer.tryReserveDraw())
        assertTrue(pacer.tryReserveDraw())
        assertFalse(pacer.canDraw())
        assertFalse(pacer.tryReserveDraw())

        // Shortly after: still no stall.
        now += VideoPacer.ENCODER_STALL_NANOS - 1
        assertFalse(pacer.canDraw())

        // Stalled: the window has room (nothing submitted) but every credit is
        // held by frames inside the encoder. One extra draw is allowed.
        now += 1
        assertTrue(pacer.canDraw())
        assertTrue(pacer.tryReserveDraw())
        assertEquals(3, pacer.snapshot().drawnNotSubmitted)

        // The stall timer restarted, so no second extra draw right away.
        assertFalse(pacer.tryReserveDraw())

        // Submission stays gated by the real window: only 2 may be submitted.
        assertTrue(pacer.reservesSubmit(codecConfig = false))
        assertTrue(pacer.reservesSubmit(codecConfig = false))
        assertFalse(pacer.reservesSubmit(codecConfig = false))
        assertEquals(0, pacer.effectiveSubmitCredits())

        // With the window full, a stall never allows more draws.
        now += 10 * VideoPacer.ENCODER_STALL_NANOS
        assertFalse(pacer.canDraw())
        assertFalse(pacer.tryReserveDraw())
    }

    @Test
    fun waitingWithoutAnEncoderReallyWaitsAlthoughCreditsAreFree() {
        val pacer = VideoPacer(frozenClock)
        pacer.onVideoStarted(maxUnacked = 2, fps = 30)
        assertTrue(pacer.canDraw())
        val waiting = CountDownLatch(1)
        val woke = CountDownLatch(1)
        val waiter = Thread {
            waiting.countDown()
            pacer.awaitWake(TimeUnit.SECONDS.toNanos(30)) { false }
            woke.countDown()
        }.apply { start() }
        waiting.await()
        assertFalse(woke.await(100, TimeUnit.MILLISECONDS))
        pacer.onClosed()
        assertTrue(woke.await(5, TimeUnit.SECONDS))
        waiter.join()

        // A start that's already waiting ends it at once.
        VideoPacer(frozenClock).awaitWake(TimeUnit.SECONDS.toNanos(30)) { true }
    }

    @Test
    fun encoderOutputResetsStallTimerAndOverdrawIsCapped() {
        var now = 0L
        val pacer = VideoPacer { now }
        pacer.onVideoStarted(maxUnacked = 1, fps = 30)
        assertTrue(pacer.tryReserveDraw())

        // Output keeps arriving, so it is not a stall.
        now += VideoPacer.ENCODER_STALL_NANOS
        pacer.onEncoderOutput()
        assertFalse(pacer.tryReserveDraw())

        // Repeated stalls allow at most MAX_ENCODER_OVERDRAW extra frames.
        var extra = 0
        repeat(10) {
            now += VideoPacer.ENCODER_STALL_NANOS
            if (pacer.tryReserveDraw()) extra += 1
        }
        assertEquals(VideoPacer.MAX_ENCODER_OVERDRAW, extra)
        assertEquals(1 + VideoPacer.MAX_ENCODER_OVERDRAW, pacer.snapshot().drawnNotSubmitted)
    }

    @Test
    fun aBreakBetweenFramesIsNotAnEncoderStall() {
        var now = 0L
        val pacer = VideoPacer { now }
        pacer.onVideoStarted(maxUnacked = 1, fps = 30)

        // Nothing is drawn for a while because the picture doesn't change.
        now += 5 * VideoPacer.ENCODER_STALL_NANOS
        assertTrue(pacer.tryReserveDraw())
        // The encoder only just got this frame, so there's no extra one yet.
        assertFalse(pacer.canDraw())
        now += VideoPacer.ENCODER_STALL_NANOS
        assertTrue(pacer.canDraw())
    }

    @Test
    fun startsPausedWithZeroCredits() {
        val pacer = VideoPacer(frozenClock)
        assertFalse(pacer.isStreaming())
        assertFalse(pacer.isClosed())
        assertEquals(0, pacer.effectiveDrawCredits())
        assertEquals(0, pacer.effectiveSubmitCredits())
        assertFalse(pacer.tryReserveDraw())
        assertFalse(pacer.reservesSubmit(codecConfig = false))
    }

    @Test
    fun drawSubmitAndWindowUpdatesReconcileExactly() {
        val pacer = VideoPacer(frozenClock)
        pacer.onVideoStarted(maxUnacked = 3, fps = 30)
        assertTrue(pacer.isStreaming())
        assertEquals(30, pacer.snapshot().fps)
        assertEquals(3, pacer.effectiveDrawCredits())
        assertEquals(3, pacer.effectiveSubmitCredits())

        // Draw frame 0 -> draw credits drop to 2, submit credits still 3.
        assertTrue(pacer.tryReserveDraw())
        assertEquals(2, pacer.effectiveDrawCredits())
        assertEquals(3, pacer.effectiveSubmitCredits())

        // Drain submits frame 0 -> moves from drawnNotSubmitted to submittedNotReflected.
        assertTrue(pacer.reservesSubmit(codecConfig = false))
        assertEquals(2, pacer.effectiveDrawCredits())
        assertEquals(2, pacer.effectiveSubmitCredits())

        // Rust processes frame 0 and reports window = 2 -> reconciles submittedNotReflected to 0.
        pacer.onVideoWindow(2)
        val snap = pacer.snapshot()
        assertEquals(0, snap.drawnNotSubmitted)
        assertEquals(0, snap.submittedNotReflected)
        assertEquals(2, snap.effectiveDrawCredits)
        assertEquals(2, snap.effectiveSubmitCredits)

        // Head unit ACKs frame 0 -> Rust reports window = 3.
        pacer.onVideoWindow(3)
        assertEquals(3, pacer.effectiveDrawCredits())
        assertEquals(3, pacer.effectiveSubmitCredits())
    }

    @Test
    fun strictMaxUnackedOneHandlesCodecConfigThenIdrWithoutOverdrawingOrDropping() {
        val pacer = VideoPacer(frozenClock)
        pacer.onVideoStarted(maxUnacked = 1, fps = 30)

        // Draw frame 0 -> window exhausted for further draws.
        assertTrue(pacer.tryReserveDraw())
        assertEquals(0, pacer.effectiveDrawCredits())
        assertFalse(pacer.tryReserveDraw())

        // MediaCodec emits BUFFER_FLAG_CODEC_CONFIG first -> takes the 1 submit credit,
        // while keeping frame 0's drawnNotSubmitted reservation intact.
        assertTrue(pacer.reservesSubmit(codecConfig = true))
        assertEquals(0, pacer.effectiveSubmitCredits())
        assertEquals(0, pacer.effectiveDrawCredits())
        assertEquals(1, pacer.snapshot().drawnNotSubmitted)
        assertEquals(1, pacer.snapshot().submittedNotReflected)

        // MediaCodec immediately emits frame 0 (IDR) -> cannot submit yet because
        // codec config holds the single credit.
        assertFalse(pacer.reservesSubmit(codecConfig = false))

        // Rust processes codec config -> window drops to 0 (submittedNotReflected -> 0).
        pacer.onVideoWindow(0)
        assertEquals(0, pacer.effectiveSubmitCredits())
        assertEquals(0, pacer.effectiveDrawCredits())

        // Head unit ACKs codec config -> Rust reports window = 1.
        // Submit credit is now 1 for frame 0, while draw credit stays 0 because frame 0
        // is still in drawnNotSubmitted!
        pacer.onVideoWindow(1)
        assertEquals(1, pacer.effectiveSubmitCredits())
        assertEquals(0, pacer.effectiveDrawCredits())

        // Drain submits frame 0 -> drawnNotSubmitted drops to 0, submittedNotReflected -> 1.
        assertTrue(pacer.reservesSubmit(codecConfig = false))
        assertEquals(0, pacer.snapshot().drawnNotSubmitted)
        assertEquals(1, pacer.snapshot().submittedNotReflected)
        assertEquals(0, pacer.effectiveDrawCredits())

        // Rust processes frame 0, then HU ACKs frame 0 -> draw credit opens for frame 1!
        pacer.onVideoWindow(0)
        pacer.onVideoWindow(1)
        assertEquals(1, pacer.effectiveDrawCredits())
        assertTrue(pacer.tryReserveDraw())
    }

    @Test
    fun ackArrivingBeforeRustReflectsInFlightSubmitNeverOverdraws() {
        val pacer = VideoPacer(frozenClock)
        pacer.onVideoStarted(maxUnacked = 2, fps = 30)

        // Frame 0 drawn, submitted, processed by Rust -> window = 1.
        assertTrue(pacer.tryReserveDraw())
        assertTrue(pacer.reservesSubmit(codecConfig = false))
        pacer.onVideoWindow(1)

        // Frame 1 drawn and submitted, but NOT yet reflected by Rust.
        assertTrue(pacer.tryReserveDraw())
        assertTrue(pacer.reservesSubmit(codecConfig = false))
        assertEquals(0, pacer.effectiveDrawCredits())

        // HU ACKs frame 0 before Rust processes frame 1 -> window rises to 2.
        // submittedNotReflected stays 1, so only 1 draw credit is free (correct!).
        pacer.onVideoWindow(2)
        assertEquals(1, pacer.effectiveDrawCredits())

        // Rust now processes frame 1 -> window drops to 1, reconciling submittedNotReflected to 0.
        pacer.onVideoWindow(1)
        assertEquals(1, pacer.effectiveDrawCredits())
        assertEquals(0, pacer.snapshot().submittedNotReflected)
    }

    @Test
    fun frameRejectedAndUnusedDrawRestoreCredits() {
        val pacer = VideoPacer(frozenClock)
        pacer.onVideoStarted(maxUnacked = 2, fps = 60)

        assertTrue(pacer.tryReserveDraw())
        assertEquals(1, pacer.effectiveDrawCredits())
        pacer.releaseUnusedDraw()
        assertEquals(2, pacer.effectiveDrawCredits())

        assertTrue(pacer.tryReserveDraw())
        assertTrue(pacer.reservesSubmit(codecConfig = false))
        assertEquals(1, pacer.effectiveSubmitCredits())

        pacer.onFrameRejected()
        assertEquals(0, pacer.snapshot().submittedNotReflected)
        assertEquals(2, pacer.effectiveSubmitCredits())
    }

    @Test
    fun pauseResetsWindowAndRestartRestoresFreshState() {
        val pacer = VideoPacer(frozenClock)
        pacer.onVideoStarted(maxUnacked = 3, fps = 30)
        assertTrue(pacer.tryReserveDraw())
        assertTrue(pacer.tryReserveDraw())

        pacer.onVideoPaused()
        assertFalse(pacer.isStreaming())
        assertEquals(0, pacer.effectiveDrawCredits())
        // Window updates while paused must be ignored.
        pacer.onVideoWindow(3)
        assertEquals(0, pacer.effectiveDrawCredits())

        pacer.onVideoStarted(maxUnacked = 4, fps = 60)
        assertTrue(pacer.isStreaming())
        assertEquals(60, pacer.snapshot().fps)
        assertEquals(4, pacer.effectiveDrawCredits())
        assertEquals(0, pacer.snapshot().drawnNotSubmitted)
        assertEquals(0, pacer.snapshot().submittedNotReflected)
    }

    @Test
    fun awaitSubmitPermitBlocksUntilAckThenResumesAndStopsOnClose() {
        val pacer = VideoPacer(frozenClock)
        pacer.onVideoStarted(maxUnacked = 1, fps = 30)
        assertTrue(pacer.tryReserveDraw())
        assertTrue(pacer.reservesSubmit(codecConfig = true))
        pacer.onVideoWindow(0)

        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val result = AtomicReference<VideoPacer.SubmitPermit>()

        val worker = Thread {
            started.countDown()
            result.set(pacer.awaitSubmitPermit(codecConfig = false, timeoutMs = 2_000L))
            finished.countDown()
        }
        worker.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))

        // Grant ACK credit from another thread.
        pacer.onVideoWindow(1)
        assertTrue(finished.await(1, TimeUnit.SECONDS))
        assertEquals(VideoPacer.SubmitPermit.READY, result.get())

        // Closing wakes a blocked waiter immediately with STOPPED.
        pacer.onVideoWindow(0)
        val closedLatch = CountDownLatch(1)
        val closeResult = AtomicReference<VideoPacer.SubmitPermit>()
        val waiter2 = Thread {
            closeResult.set(pacer.awaitSubmitPermit(codecConfig = false, timeoutMs = 2_000L))
            closedLatch.countDown()
        }
        waiter2.start()
        Thread.sleep(20)
        pacer.onClosed()
        assertTrue(closedLatch.await(1, TimeUnit.SECONDS))
        assertEquals(VideoPacer.SubmitPermit.STOPPED, closeResult.get())
        assertTrue(pacer.isClosed())
    }
}
