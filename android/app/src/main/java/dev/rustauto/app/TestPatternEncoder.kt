package dev.rustauto.app

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardware `MediaCodec` H.264 Baseline test-pattern video source paced by
 * [VideoPacer] before rendering into the encoder's input [Surface].
 *
 * All `on*` methods are safe to call directly on the Rust JNI callback thread:
 * they perform only fast lock/atomic updates and hand off MediaCodec creation,
 * drawing, keyframe requests, and teardown to the dedicated `"rustauto-video-draw"`
 * and `"rustauto-video-drain"` threads.
 */
class TestPatternEncoder(
    private val sessionHandle: SessionHandle,
    private val onFrameSubmitted: (Long) -> Unit,
    private val onEncoderError: (String) -> Unit,
) {
    private data class StartConfig(
        val width: Int,
        val height: Int,
        val fps: Int,
        val maxUnacked: Int,
    )

    private class ActiveCodec(
        val codec: MediaCodec,
        val inputSurface: Surface,
        val config: StartConfig,
        val stopFlag: AtomicBoolean,
        val drainThread: Thread,
    )

    private val pacer = VideoPacer()
    private val pendingStart = AtomicReference<StartConfig?>(null)
    private val pendingSyncFrame = AtomicBoolean(false)
    private val totalFramesSubmitted = java.util.concurrent.atomic.AtomicLong(0L)

    private val controlThread: Thread = Thread(
        { runControlAndDrawLoop() },
        "rustauto-video-draw",
    ).apply { start() }

    /** Called on Rust event thread: schedules encoder creation on worker thread. */
    fun onVideoStarted(width: Int, height: Int, fps: Int, maxUnacked: Int) {
        val safeWidth = width.coerceAtLeast(16)
        val safeHeight = height.coerceAtLeast(16)
        val safeFps = fps.coerceAtLeast(1)
        val safeMaxUnacked = maxUnacked.coerceAtLeast(1)
        pendingStart.set(StartConfig(safeWidth, safeHeight, safeFps, safeMaxUnacked))
        pacer.onVideoStarted(safeMaxUnacked, safeFps)
    }

    /** Called on Rust event thread: requests an H.264 IDR sync frame. */
    fun onKeyframeNeeded() {
        pendingSyncFrame.set(true)
        pacer.signalWake()
    }

    /** Called on Rust event thread: stops drawing immediately. */
    fun onVideoPaused() {
        pacer.onVideoPaused()
    }

    /** Called on Rust event thread: updates head-unit available credit count. */
    fun onVideoWindow(available: Int) {
        pacer.onVideoWindow(available)
    }

    /** Called on Rust event thread: reconciles a rejected frame credit. */
    fun onFrameRejected() {
        pacer.onFrameRejected()
    }

    /** Called on Rust event thread or service stop: triggers async encoder release. */
    fun onClosed() {
        pacer.onClosed()
    }

    /** Signals close and waits briefly for encoder threads to release resources. */
    fun closeAndJoin(timeoutMs: Long = 1_500L) {
        pacer.onClosed()
        if (Thread.currentThread() !== controlThread) {
            try {
                controlThread.join(timeoutMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun runControlAndDrawLoop() {
        var active: ActiveCodec? = null
        var frameNumber = 0L
        var streamStartNanos = System.nanoTime()
        var nextFrameDueNanos = 0L

        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val boxPaint = Paint().apply {
            color = Color.argb(190, 0, 0, 0)
            style = Paint.Style.FILL
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.CENTER
        }
        val progressPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        try {
            while (!pacer.isClosed()) {
                val startReq = pendingStart.getAndSet(null)
                if (startReq != null) {
                    teardownActive(active)
                    active = null
                    nextFrameDueNanos = 0L
                    frameNumber = 0L
                    streamStartNanos = System.nanoTime()

                    active = createActiveEncoder(startReq)
                    if (active == null) {
                        pacer.onVideoPaused()
                        continue
                    }
                    // Fresh MediaCodec always starts with SPS/PPS + IDR; still clear any
                    // paired initial KeyframeNeeded flag to avoid a redundant sync request.
                    pendingSyncFrame.set(false)
                }

                val current = active
                if (current == null || !pacer.isStreaming()) {
                    nextFrameDueNanos = 0L
                    pacer.awaitDrawOrWake(
                        timeoutNanos = 100_000_000L,
                        wakeCondition = { pendingStart.get() != null },
                    )
                    continue
                }

                if (pendingSyncFrame.getAndSet(false)) {
                    requestSyncFrame(current.codec)
                }

                // Wait until head unit's credit window has room BEFORE drawing
                // (or the pacer's encoder-stall allowance applies).
                if (!pacer.canDraw()) {
                    pacer.awaitDrawOrWake(
                        timeoutNanos = 50_000_000L,
                        wakeCondition = {
                            pendingStart.get() != null || pendingSyncFrame.get()
                        },
                    )
                    continue
                }

                // Pace to the negotiated FPS without busy-looping.
                val nowNanos = System.nanoTime()
                if (nextFrameDueNanos > 0L && nowNanos < nextFrameDueNanos) {
                    pacer.sleepPacing(
                        waitNanos = nextFrameDueNanos - nowNanos,
                        wakeCondition = {
                            pendingStart.get() != null || pendingSyncFrame.get()
                        },
                    )
                    continue
                }

                if (!pacer.tryReserveDraw()) {
                    continue
                }

                if (pendingSyncFrame.getAndSet(false)) {
                    requestSyncFrame(current.codec)
                }

                val drawTimeNanos = System.nanoTime()
                val elapsedSecs = (drawTimeNanos - streamStartNanos) / 1_000_000_000.0
                val drawn = drawTestPatternFrame(
                    surface = current.inputSurface,
                    width = current.config.width,
                    height = current.config.height,
                    fps = current.config.fps,
                    elapsedSecs = elapsedSecs,
                    frameNumber = frameNumber,
                    barPaint = barPaint,
                    boxPaint = boxPaint,
                    textPaint = textPaint,
                    progressPaint = progressPaint,
                )
                if (!drawn) {
                    pacer.releaseUnusedDraw()
                    teardownActive(active)
                    active = null
                    continue
                }

                frameNumber += 1L
                val frameIntervalNanos = 1_000_000_000L / current.config.fps.coerceAtLeast(1)
                nextFrameDueNanos = if (
                    nextFrameDueNanos > 0L &&
                    (drawTimeNanos - nextFrameDueNanos) <= frameIntervalNanos
                ) {
                    nextFrameDueNanos + frameIntervalNanos
                } else {
                    drawTimeNanos + frameIntervalNanos
                }
            }
        } finally {
            teardownActive(active)
        }
    }

    private fun createActiveEncoder(config: StartConfig): ActiveCodec? {
        var codec: MediaCodec? = null
        var surface: Surface? = null
        try {
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = encoder

            configureEncoder(encoder, config)
            val inputSurface = encoder.createInputSurface()
            surface = inputSurface
            encoder.start()

            val stopFlag = AtomicBoolean(false)
            val drainThread = Thread(
                { runDrainLoop(encoder, stopFlag) },
                "rustauto-video-drain",
            )
            drainThread.start()

            Log.i(
                TAG,
                "MediaCodec H.264 encoder started: ${config.width}x${config.height} @ ${config.fps} fps (max_unacked=${config.maxUnacked})",
            )
            return ActiveCodec(encoder, inputSurface, config, stopFlag, drainThread)
        } catch (err: Throwable) {
            Log.e(TAG, "Failed to start MediaCodec H.264 encoder", err)
            onEncoderError("Encoder start failed: ${err.message}")
            try { surface?.release() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            return null
        }
    }

    private fun configureEncoder(encoder: MediaCodec, config: StartConfig) {
        val primary = buildVideoFormat(config, includeProfile = true, includeLatency = true)
        try {
            encoder.configure(primary, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return
        } catch (err: Throwable) {
            Log.w(TAG, "Primary MediaCodec Baseline/latency config rejected; retrying fallback", err)
        }

        // Fallback if a device HAL rejects KEY_LATENCY or explicit profile/level hints.
        val fallback = buildVideoFormat(config, includeProfile = false, includeLatency = false)
        encoder.configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    private fun buildVideoFormat(
        config: StartConfig,
        includeProfile: Boolean,
        includeLatency: Boolean,
    ): MediaFormat {
        return MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            config.width,
            config.height,
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, TARGET_BITRATE_BPS)
            setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_I_FRAME_INTERVAL_SECS)
            // Baseline has no B-frames; also set KEY_MAX_B_FRAMES = 0 explicitly (API 29+).
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (includeProfile) {
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                )
                setInteger(MediaFormat.KEY_LEVEL, chooseAvcLevel(config.width, config.height, config.fps))
            }
            if (includeLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
        }
    }

    private fun chooseAvcLevel(width: Int, height: Int, fps: Int): Int {
        val pixels = width.toLong() * height.toLong()
        return when {
            pixels <= 1280L * 720L && fps <= 30 -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
            pixels <= 1920L * 1080L && fps <= 30 -> MediaCodecInfo.CodecProfileLevel.AVCLevel4
            else -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
        }
    }

    private fun requestSyncFrame(codec: MediaCodec) {
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
        runCatching {
            codec.setParameters(params)
        }.onFailure { err ->
            Log.w(TAG, "Failed to request H.264 sync frame", err)
        }
    }

    private fun drawTestPatternFrame(
        surface: Surface,
        width: Int,
        height: Int,
        fps: Int,
        elapsedSecs: Double,
        frameNumber: Long,
        barPaint: Paint,
        boxPaint: Paint,
        textPaint: Paint,
        progressPaint: Paint,
    ): Boolean {
        val canvas: Canvas = try {
            surface.lockHardwareCanvas()
        } catch (err: Throwable) {
            Log.e(TAG, "lockHardwareCanvas failed", err)
            onEncoderError("Canvas draw failed: ${err.message}")
            return false
        }

        try {
            val w = canvas.width.toFloat()
            val h = canvas.height.toFloat()
            val barWidth = w / COLOUR_BARS.size
            for (i in COLOUR_BARS.indices) {
                barPaint.color = COLOUR_BARS[i]
                val left = i * barWidth
                val right = if (i == COLOUR_BARS.lastIndex) w else (i + 1) * barWidth
                canvas.drawRect(left, 0f, right, h, barPaint)
            }

            // Dark translucent center banner so the timer and frame count stay legible.
            val boxLeft = w * 0.12f
            val boxRight = w * 0.88f
            val boxTop = h * 0.22f
            val boxBottom = h * 0.78f
            canvas.drawRect(boxLeft, boxTop, boxRight, boxBottom, boxPaint)

            val centerX = w * 0.5f
            textPaint.textSize = (h * 0.075f).coerceAtLeast(18f)
            canvas.drawText(
                "rustauto  ${width}x${height} @ ${fps}fps",
                centerX,
                h * 0.36f,
                textPaint,
            )

            textPaint.textSize = (h * 0.18f).coerceAtLeast(36f)
            canvas.drawText(
                String.format(Locale.US, "%.2f s", elapsedSecs),
                centerX,
                h * 0.57f,
                textPaint,
            )

            textPaint.textSize = (h * 0.09f).coerceAtLeast(22f)
            canvas.drawText(
                String.format(Locale.US, "Frame #%06d", frameNumber),
                centerX,
                h * 0.71f,
                textPaint,
            )

            // Moving sweep bar along the bottom edge makes dropped frames easy to spot.
            val stripHeight = (h * 0.04f).coerceAtLeast(8f)
            val markerWidth = (w * 0.08f).coerceAtLeast(24f)
            val travel = (w - markerWidth).coerceAtLeast(1f)
            val phase = ((frameNumber % (fps.coerceAtLeast(1) * 2L)).toFloat()) /
                (fps.coerceAtLeast(1) * 2L).toFloat()
            val markerLeft = phase * travel
            canvas.drawRect(
                markerLeft,
                h - stripHeight,
                markerLeft + markerWidth,
                h,
                progressPaint,
            )
        } finally {
            try {
                surface.unlockCanvasAndPost(canvas)
            } catch (err: Throwable) {
                Log.e(TAG, "unlockCanvasAndPost failed", err)
                onEncoderError("Canvas post failed: ${err.message}")
                return false
            }
        }
        return true
    }

    private fun runDrainLoop(codec: MediaCodec, stopFlag: AtomicBoolean) {
        val info = MediaCodec.BufferInfo()
        // Last SPS/PPS from this encoder, re-sent in-band before each IDR that
        // lacks them. The DHU needs the parameter sets in the stream with the
        // IDR; a separate codec-config message alone left it unable to decode.
        var lastCodecConfig: ByteArray? = null
        while (!stopFlag.get() && !pacer.isClosed()) {
            val outIndex = try {
                codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
            } catch (err: Throwable) {
                if (!stopFlag.get() && !pacer.isClosed()) {
                    Log.e(TAG, "MediaCodec dequeueOutputBuffer failed", err)
                    onEncoderError("Encoder drain failed: ${err.message}")
                }
                break
            }

            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                continue
            }
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                Log.i(TAG, "MediaCodec output format: ${codec.outputFormat}")
                continue
            }
            if (outIndex < 0) {
                continue
            }
            pacer.onEncoderOutput()

            try {
                if (info.size <= 0) {
                    continue
                }
                val buffer = codec.getOutputBuffer(outIndex) ?: continue
                val isCodecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val ptsUs = if (isCodecConfig) 0L else info.presentationTimeUs.coerceAtLeast(0L)

                // Never drop an encoded buffer while streaming: wait until the head
                // unit's credit window has room before submitting to Rust.
                var permitted = false
                while (!stopFlag.get() && !pacer.isClosed()) {
                    when (pacer.awaitSubmitPermit(isCodecConfig, 50L) { stopFlag.get() }) {
                        VideoPacer.SubmitPermit.READY -> {
                            permitted = true
                            break
                        }
                        VideoPacer.SubmitPermit.RETRY -> continue
                        VideoPacer.SubmitPermit.STOPPED -> break
                    }
                }
                if (!permitted) {
                    continue
                }

                val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                if (isCodecConfig) {
                    lastCodecConfig = copyBytes(buffer, info.offset, info.size)
                }
                val csd = lastCodecConfig
                val rc = if (!isCodecConfig && isKeyFrame && csd != null &&
                    H264.firstNalType(buffer, info.offset, info.size) != H264.NAL_TYPE_SPS
                ) {
                    val merged = ByteBuffer.allocateDirect(csd.size + info.size)
                    merged.put(csd)
                    val src = buffer.duplicate()
                    src.limit(info.offset + info.size)
                    src.position(info.offset)
                    merged.put(src)
                    sessionHandle.submitVideo(
                        buffer = merged,
                        offset = 0,
                        size = merged.capacity(),
                        ptsUs = ptsUs,
                        codecConfig = false,
                    )
                } else {
                    sessionHandle.submitVideo(
                        buffer = buffer,
                        offset = info.offset,
                        size = info.size,
                        ptsUs = ptsUs,
                        codecConfig = isCodecConfig,
                    )
                }
                if (rc != 0) {
                    Log.i(TAG, "nativeSubmitVideo returned $rc; stopping drain thread")
                    pacer.onClosed()
                    break
                }
                if (!isCodecConfig) {
                    val sent = totalFramesSubmitted.incrementAndGet()
                    onFrameSubmitted(sent)
                }
            } finally {
                try { codec.releaseOutputBuffer(outIndex, false) } catch (_: Throwable) {}
            }
        }
    }

    private fun copyBytes(buffer: ByteBuffer, offset: Int, size: Int): ByteArray {
        val src = buffer.duplicate()
        src.limit(offset + size)
        src.position(offset)
        val out = ByteArray(size)
        src.get(out)
        return out
    }

    private fun teardownActive(active: ActiveCodec?) {
        if (active == null) return
        active.stopFlag.set(true)
        pacer.signalWake()
        try {
            active.drainThread.join(1_000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try { active.codec.stop() } catch (_: Throwable) {}
        try { active.codec.release() } catch (_: Throwable) {}
        try { active.inputSurface.release() } catch (_: Throwable) {}
        Log.i(TAG, "MediaCodec H.264 encoder released")
    }

    companion object {
        private const val TAG = "rustauto"
        private const val TARGET_BITRATE_BPS = 4_000_000
        private const val KEY_I_FRAME_INTERVAL_SECS = 1
        private const val DEQUEUE_TIMEOUT_US = 10_000L

        private val COLOUR_BARS = intArrayOf(
            Color.rgb(235, 235, 235), // White
            Color.rgb(235, 235, 16),  // Yellow
            Color.rgb(16, 235, 235),  // Cyan
            Color.rgb(16, 235, 16),   // Green
            Color.rgb(235, 16, 235),  // Magenta
            Color.rgb(235, 16, 16),   // Red
            Color.rgb(16, 16, 235),   // Blue
            Color.rgb(16, 16, 16),    // Black
        )
    }
}
