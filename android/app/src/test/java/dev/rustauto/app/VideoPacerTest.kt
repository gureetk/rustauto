package dev.rustauto.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VideoPacerTest {

    @Test
    fun startsPausedWithZeroCredits() {
        val pacer = VideoPacer()
        assertFalse(pacer.isStreaming())
        assertFalse(pacer.isClosed())
        assertEquals(0, pacer.effectiveDrawCredits())
        assertEquals(0, pacer.effectiveSubmitCredits())
        assertFalse(pacer.tryReserveDraw())
        assertFalse(pacer.tryReserveSubmit(codecConfig = false))
    }

    @Test
    fun drawSubmitAndWindowUpdatesReconcileExactly() {
        val pacer = VideoPacer()
        pacer.onVideoStarted(maxUnacked = 3, fps = 30)
        assertTrue(pacer.isStreaming())
        assertEquals(30, pacer.currentFps())
        assertEquals(3, pacer.effectiveDrawCredits())
        assertEquals(3, pacer.effectiveSubmitCredits())

        // Draw frame 0 -> draw credits drop to 2, submit credits still 3.
        assertTrue(pacer.tryReserveDraw())
        assertEquals(2, pacer.effectiveDrawCredits())
        assertEquals(3, pacer.effectiveSubmitCredits())

        // Drain submits frame 0 -> moves from drawnNotSubmitted to submittedNotReflected.
        assertTrue(pacer.tryReserveSubmit(codecConfig = false))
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
        val pacer = VideoPacer()
        pacer.onVideoStarted(maxUnacked = 1, fps = 30)

        // Draw frame 0 -> window exhausted for further draws.
        assertTrue(pacer.tryReserveDraw())
        assertEquals(0, pacer.effectiveDrawCredits())
        assertFalse(pacer.tryReserveDraw())

        // MediaCodec emits BUFFER_FLAG_CODEC_CONFIG first -> takes the 1 submit credit,
        // while keeping frame 0's drawnNotSubmitted reservation intact.
        assertTrue(pacer.tryReserveSubmit(codecConfig = true))
        assertEquals(0, pacer.effectiveSubmitCredits())
        assertEquals(0, pacer.effectiveDrawCredits())
        assertEquals(1, pacer.snapshot().drawnNotSubmitted)
        assertEquals(1, pacer.snapshot().submittedNotReflected)

        // MediaCodec immediately emits frame 0 (IDR) -> cannot submit yet because
        // codec config holds the single credit.
        assertFalse(pacer.tryReserveSubmit(codecConfig = false))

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
        assertTrue(pacer.tryReserveSubmit(codecConfig = false))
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
        val pacer = VideoPacer()
        pacer.onVideoStarted(maxUnacked = 2, fps = 30)

        // Frame 0 drawn, submitted, processed by Rust -> window = 1.
        assertTrue(pacer.tryReserveDraw())
        assertTrue(pacer.tryReserveSubmit(codecConfig = false))
        pacer.onVideoWindow(1)

        // Frame 1 drawn and submitted, but NOT yet reflected by Rust.
        assertTrue(pacer.tryReserveDraw())
        assertTrue(pacer.tryReserveSubmit(codecConfig = false))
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
        val pacer = VideoPacer()
        pacer.onVideoStarted(maxUnacked = 2, fps = 60)

        assertTrue(pacer.tryReserveDraw())
        assertEquals(1, pacer.effectiveDrawCredits())
        pacer.releaseUnusedDraw()
        assertEquals(2, pacer.effectiveDrawCredits())

        assertTrue(pacer.tryReserveDraw())
        assertTrue(pacer.tryReserveSubmit(codecConfig = false))
        assertEquals(1, pacer.effectiveSubmitCredits())

        pacer.onFrameRejected()
        assertEquals(0, pacer.snapshot().submittedNotReflected)
        assertEquals(2, pacer.effectiveSubmitCredits())
    }

    @Test
    fun pauseResetsWindowAndRestartRestoresFreshState() {
        val pacer = VideoPacer()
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
        assertEquals(60, pacer.currentFps())
        assertEquals(4, pacer.effectiveDrawCredits())
        assertEquals(0, pacer.snapshot().drawnNotSubmitted)
        assertEquals(0, pacer.snapshot().submittedNotReflected)
    }

    @Test
    fun awaitSubmitPermitBlocksUntilAckThenResumesAndStopsOnClose() {
        val pacer = VideoPacer()
        pacer.onVideoStarted(maxUnacked = 1, fps = 30)
        assertTrue(pacer.tryReserveDraw())
        assertTrue(pacer.tryReserveSubmit(codecConfig = true))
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
