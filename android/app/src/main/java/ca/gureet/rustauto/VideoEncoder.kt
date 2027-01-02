package ca.gureet.rustauto

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import ca.gureet.rustauto.compositor.Compositor
import ca.gureet.rustauto.compositor.LayerStack
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Which of the car's screens a video stream is for. [label] names it in the log. */
enum class VideoStream(val label: String, val threadName: String) {
    MAIN("video", "rustauto-video"),
    DRIVER_DISPLAY("driver display", "rustauto-driver"),
}

/**
 * Hardware `MediaCodec` video source: H.264 Baseline, or H.265 Main for a head
 * unit that asks for it. Each frame is composed from [layers] by a GL
 * [Compositor] into the encoder's input [Surface],
 * paced before drawing: by [VideoPacer] to what the head unit has room for,
 * and by [FrameSchedule] to the rate and the changes in the picture that
 * [tuning] asks for.
 *
 * When the encoder or a frame fails, the stream is restarted, which brings a
 * new encoder ([PictureRecovery]). [onGaveUp] is told once that hasn't helped.
 *
 * All `on*` methods are safe to call directly on the Rust JNI callback thread:
 * they perform only fast lock/atomic updates and hand off MediaCodec creation,
 * composing, keyframe requests, and teardown to the dedicated
 * `"rustauto-video-draw"` (which owns the GL context) and
 * `"rustauto-video-drain"` threads, or their own two for another [stream].
 */
class VideoEncoder(
    private val sessionHandle: SessionHandle,
    /** What to draw. Any thread may change it; see [LayerStack]. */
    val layers: LayerStack,
    /** The frame rate limit and skipping as set now. Asked for every frame, so a change applies at once. */
    private val tuning: () -> VideoTuning,
    private val onFrameSubmitted: (Long) -> Unit,
    private val onGaveUp: () -> Unit,
    private val stream: VideoStream = VideoStream.MAIN,
) {
    private data class StartConfig(
        val codec: VideoCodec,
        val width: Int,
        val height: Int,
        val fps: Int,
        val maxUnacked: Int,
    )

    private class ActiveCodec(
        val codec: MediaCodec,
        val inputSurface: Surface,
        val target: Compositor.Target,
        val config: StartConfig,
        val stopFlag: AtomicBoolean,
        /** Set by the drain thread when the encoder failed. */
        val failed: AtomicBoolean,
        val drainThread: Thread,
    )

    private val pacer = VideoPacer()
    private val pendingStart = AtomicReference<StartConfig?>(null)
    private val pendingSyncFrame = AtomicBoolean(false)
    private val totalFramesSubmitted = java.util.concurrent.atomic.AtomicLong(0L)

    /** Frames drawn into the encoder, and left out as unchanged, since the last stats line ([runDrainLoop]). */
    private val framesDrawn = java.util.concurrent.atomic.AtomicInteger(0)
    private val framesSkipped = java.util.concurrent.atomic.AtomicInteger(0)

    /** The settings the draw thread last used, for the stats line. */
    @Volatile
    private var tuningInUse = VideoTuning()

    private val controlThread: Thread = Thread(
        { runControlAndDrawLoop() },
        "${stream.threadName}-draw",
    ).apply { start() }

    /** Called on Rust event thread: schedules encoder creation on worker thread. */
    fun onVideoStarted(codec: VideoCodec, width: Int, height: Int, fps: Int, maxUnacked: Int) {
        val safeWidth = width.coerceAtLeast(16)
        val safeHeight = height.coerceAtLeast(16)
        val safeFps = fps.coerceAtLeast(1)
        val safeMaxUnacked = maxUnacked.coerceAtLeast(1)
        pendingStart.set(StartConfig(codec, safeWidth, safeHeight, safeFps, safeMaxUnacked))
        pacer.onVideoStarted(safeMaxUnacked, safeFps)
    }

    /** Called on Rust event thread: requests an IDR sync frame. */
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

    /**
     * Called on Rust event thread: reconciles a rejected frame credit. The
     * frames after it build on the lost one, so asks for a keyframe.
     */
    fun onFrameRejected() {
        pendingSyncFrame.set(true)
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
        var compositor: Compositor? = null
        var active: ActiveCodec? = null
        val schedule = FrameSchedule()
        val recovery = PictureRecovery()
        // The settings as last logged for this stream.
        var logged: VideoTuning? = null
        // A keyframe was asked for: the next frame goes out even if nothing changed.
        var keyframeOwed = false

        try {
            while (!pacer.isClosed()) {
                val startReq = pendingStart.getAndSet(null)
                if (startReq != null) {
                    teardownActive(compositor, active)
                    active = null
                    schedule.reset()
                    logged = null
                    recovery.onStarting(System.nanoTime())

                    // The GL context lives as long as this thread, so layers
                    // stay attached across encoder restarts.
                    val comp = compositor ?: createCompositor()
                    compositor = comp
                    active = comp?.let { createActiveEncoder(it, startReq) }
                    if (active == null) onStreamFailed(recovery)
                    // Fresh MediaCodec always starts with SPS/PPS + IDR; still clear any
                    // paired initial KeyframeNeeded flag to avoid a redundant sync request.
                    pendingSyncFrame.set(false)
                }

                if (active?.failed?.get() == true) {
                    teardownActive(compositor, active)
                    active = null
                    onStreamFailed(recovery)
                }

                val current = active
                val comp = compositor
                if (current == null || comp == null || !pacer.isStreaming()) {
                    schedule.reset()
                    if (recovery.takeRetry(System.nanoTime(), pacer.isStreaming())) {
                        Log.i(TAG, "${stream.label}: restarting the stream after a failure")
                        sessionHandle.recoverVideo(stream)
                    }
                    // The driver display's copy of the map carries on while the car shows its own main screen.
                    val mirroring = comp?.mirrorMapWhileIdle() == true
                    pacer.awaitWake(
                        timeoutNanos = if (mirroring) 1_000_000_000L / tuning().limit.fps else 100_000_000L,
                        wakeCondition = { pendingStart.get() != null },
                    )
                    continue
                }

                if (pendingSyncFrame.getAndSet(false)) {
                    requestSyncFrame(current.codec)
                    keyframeOwed = true
                }

                // Wait until head unit's credit window has room BEFORE drawing
                // (or the pacer's encoder-stall allowance applies).
                if (!pacer.canDraw()) {
                    pacer.awaitDrawOrWake(
                        timeoutNanos = 50_000_000L,
                        wakeCondition = {
                            pendingStart.get() != null || pendingSyncFrame.get() || current.failed.get()
                        },
                    )
                    continue
                }

                // Pace to the frame rate without busy-looping.
                val waitNanos = schedule.waitNanos(System.nanoTime())
                if (waitNanos > 0L) {
                    pacer.sleepPacing(
                        waitNanos = waitNanos,
                        wakeCondition = {
                            pendingStart.get() != null || pendingSyncFrame.get()
                        },
                    )
                    continue
                }

                val settings = tuning()
                if (settings != logged) {
                    val what = if (logged == null) "${stream.label} settings" else "${stream.label} settings changed"
                    Log.i(TAG, "$what: ${settings.describe(current.config.fps)}")
                    logged = settings
                    tuningInUse = settings
                }
                val fps = settings.fps(current.config.fps)

                // Take in every layer's newest picture even if this frame is
                // then left out, so the car app never waits for the car.
                val changed = comp.update(current.target) || keyframeOwed
                comp.mirrorMap()
                val drawTimeNanos = System.nanoTime()
                if (!schedule.shouldSend(drawTimeNanos, changed, settings.skipUnchanged)) {
                    schedule.onSkipped(drawTimeNanos, fps)
                    framesSkipped.incrementAndGet()
                    continue
                }

                if (!pacer.tryReserveDraw()) {
                    continue
                }

                if (pendingSyncFrame.getAndSet(false)) {
                    requestSyncFrame(current.codec)
                }

                if (!comp.render(current.target, drawTimeNanos)) {
                    pacer.releaseUnusedDraw()
                    teardownActive(comp, active)
                    active = null
                    onStreamFailed(recovery)
                    continue
                }
                framesDrawn.incrementAndGet()
                keyframeOwed = false
                schedule.onSent(drawTimeNanos, changed, fps)
            }
        } finally {
            teardownActive(compositor, active)
            compositor?.release()
        }
    }

    /** The stream has no encoder any more: plans a restart, or gives up. The cause is already logged. */
    private fun onStreamFailed(recovery: PictureRecovery) {
        if (pacer.isClosed() || recovery.onFailed(System.nanoTime())) return
        Log.e(TAG, "${stream.label}: restarting the stream hasn't helped; giving up")
        onGaveUp()
    }

    private fun createCompositor(): Compositor? = try {
        Compositor(layers).also { Log.i(TAG, "GL compositor ready") }
    } catch (err: Throwable) {
        Log.e(TAG, "Failed to set up the GL compositor", err)
        null
    }

    private fun createActiveEncoder(compositor: Compositor, config: StartConfig): ActiveCodec? {
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var target: Compositor.Target? = null
        try {
            val encoder = MediaCodec.createEncoderByType(mimeType(config.codec))
            codec = encoder

            configureEncoder(encoder, config)
            val inputSurface = encoder.createInputSurface()
            surface = inputSurface
            val glTarget = compositor.createTarget(inputSurface, config.width, config.height)
            target = glTarget
            encoder.start()

            val stopFlag = AtomicBoolean(false)
            val failed = AtomicBoolean(false)
            val drainThread = Thread(
                {
                    try {
                        runDrainLoop(encoder, config.codec, stopFlag)
                    } catch (err: RuntimeException) {
                        if (!stopFlag.get() && !pacer.isClosed()) {
                            Log.e(TAG, "Reading from the encoder failed", err)
                            failed.set(true)
                            pacer.signalWake()
                        }
                    }
                },
                "${stream.threadName}-drain",
            )
            drainThread.start()

            Log.i(
                TAG,
                "MediaCodec ${config.codec.label} encoder started for the ${stream.label}: ${config.width}x${config.height} @ ${config.fps} fps (max_unacked=${config.maxUnacked})",
            )
            return ActiveCodec(encoder, inputSurface, glTarget, config, stopFlag, failed, drainThread)
        } catch (err: Throwable) {
            Log.e(TAG, "Failed to start MediaCodec ${config.codec.label} encoder", err)
            try { target?.let { compositor.destroyTarget(it) } } catch (_: Throwable) {}
            try { surface?.release() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            return null
        }
    }

    private fun configureEncoder(encoder: MediaCodec, config: StartConfig) {
        // H.264 head units are only required to decode Baseline, and H.265
        // ones Main, so give that up last: first drop the level and latency
        // hints, and only if the phone refuses the profile altogether let it
        // pick its own.
        val profile = if (config.codec == VideoCodec.H265) "Main" else "Baseline"
        val attempts = listOf(
            "$profile with level and latency" to
                buildVideoFormat(config, includeProfile = true, includeLevel = true, includeLatency = true),
            "$profile without level or latency" to
                buildVideoFormat(config, includeProfile = true, includeLevel = false, includeLatency = false),
            "the encoder's default profile" to
                buildVideoFormat(config, includeProfile = false, includeLevel = false, includeLatency = false),
        )
        var lastError: Throwable? = null
        for ((index, attempt) in attempts.withIndex()) {
            val (name, format) = attempt
            try {
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                if (index == attempts.lastIndex) {
                    Log.w(TAG, "Encoder refused $profile; using $name, which the car may not decode")
                } else if (index > 0) {
                    Log.w(TAG, "Encoder configured with $name")
                }
                return
            } catch (err: Throwable) {
                Log.w(TAG, "MediaCodec rejected $name", err)
                lastError = err
            }
        }
        throw lastError ?: IllegalStateException("MediaCodec configure failed")
    }

    private fun mimeType(codec: VideoCodec): String = when (codec) {
        VideoCodec.H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
        VideoCodec.H265 -> MediaFormat.MIMETYPE_VIDEO_HEVC
    }

    private fun buildVideoFormat(
        config: StartConfig,
        includeProfile: Boolean,
        includeLevel: Boolean,
        includeLatency: Boolean,
    ): MediaFormat {
        val h265 = config.codec == VideoCodec.H265
        return MediaFormat.createVideoFormat(
            mimeType(config.codec),
            config.width,
            config.height,
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, chooseBitrate(config.width, config.height, config.fps))
            setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_I_FRAME_INTERVAL_SECS)
            // Baseline has no B-frames, but Main does: rule them out for both (API 29+).
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (includeProfile) {
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    if (h265) {
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                    } else {
                        MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
                    },
                )
            }
            if (includeLevel) {
                setInteger(
                    MediaFormat.KEY_LEVEL,
                    if (h265) {
                        chooseHevcLevel(config.width, config.height, config.fps)
                    } else {
                        chooseAvcLevel(config.width, config.height, config.fps)
                    },
                )
            }
            if (includeLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
        }
    }

    /**
     * The lowest H.264 level that fits the stream, so a head unit's decoder
     * is never asked for more than it needs. Levels are limited by
     * macroblocks per frame and per second (ITU-T H.264 Table A-1).
     */
    private fun chooseAvcLevel(width: Int, height: Int, fps: Int): Int {
        val mbs = ((width + 15) / 16).toLong() * ((height + 15) / 16).toLong()
        val mbps = mbs * fps
        return when {
            mbs <= 3_600 && mbps <= 108_000 -> MediaCodecInfo.CodecProfileLevel.AVCLevel31 // 720p30
            mbs <= 5_120 && mbps <= 216_000 -> MediaCodecInfo.CodecProfileLevel.AVCLevel32 // 720p60
            mbs <= 8_192 && mbps <= 245_760 -> MediaCodecInfo.CodecProfileLevel.AVCLevel4 // 1080p30
            mbs <= 8_704 && mbps <= 522_240 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42 // 1080p60
            mbs <= 22_080 && mbps <= 589_824 -> MediaCodecInfo.CodecProfileLevel.AVCLevel5 // 1440p30
            mbs <= 36_864 && mbps <= 983_040 -> MediaCodecInfo.CodecProfileLevel.AVCLevel51 // 2160p30
            else -> MediaCodecInfo.CodecProfileLevel.AVCLevel52 // 2160p60
        }
    }

    /**
     * The lowest H.265 Main tier level that fits the stream. Levels are
     * limited by luma samples per picture and per second (ITU-T H.265 Tables
     * A.8 and A.9).
     */
    private fun chooseHevcLevel(width: Int, height: Int, fps: Int): Int {
        val samples = ((width + 15) / 16 * 16).toLong() * ((height + 15) / 16 * 16).toLong()
        val perSecond = samples * fps
        return when {
            samples <= 983_040 && perSecond <= 33_177_600 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel31 // 720p30
            samples <= 2_228_224 && perSecond <= 66_846_720 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4 // 1080p30
            samples <= 2_228_224 && perSecond <= 133_693_440 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41 // 1080p60
            samples <= 8_912_896 && perSecond <= 267_386_880 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5 // 2160p30
            samples <= 8_912_896 && perSecond <= 534_773_760 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51 // 2160p60
            else -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52
        }
    }

    /** About 4 Mbit/s at 720p30, scaled with pixels per second and capped. */
    private fun chooseBitrate(width: Int, height: Int, fps: Int): Int {
        val perSecond = width.toLong() * height.toLong() * fps
        val scaled = BASE_BITRATE_BPS * perSecond / (1280L * 720L * 30L)
        return scaled.coerceIn(BASE_BITRATE_BPS, MAX_BITRATE_BPS).toInt()
    }

    private fun requestSyncFrame(codec: MediaCodec) {
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
        runCatching {
            codec.setParameters(params)
        }.onFailure { err ->
            Log.w(TAG, "Failed to request a sync frame", err)
        }
    }

    /** Hands what the encoder puts out to the car. Throws if the encoder fails. */
    private fun runDrainLoop(codec: MediaCodec, videoCodec: VideoCodec, stopFlag: AtomicBoolean) {
        val info = MediaCodec.BufferInfo()
        // Last parameter sets (codec config) from this encoder, re-sent in-band before each IDR that
        // lacks them. The DHU needs the parameter sets in the stream with the
        // IDR; a separate codec-config message alone left it unable to decode.
        var lastCodecConfig: ByteArray? = null
        // One line every STATS_INTERVAL_NANOS: frames drawn, left out, encoded
        // and sent, the settings in use, how long a frame takes from drawing
        // to the car, and how long the phone waited for the car's go-ahead.
        // Lag inside the phone shows here.
        var statsStart = System.nanoTime()
        var encoded = 0
        var sent = 0
        var latencySumUs = 0L
        var latencyMaxUs = 0L
        var waitedNanos = 0L
        framesDrawn.set(0)
        framesSkipped.set(0)
        while (!stopFlag.get() && !pacer.isClosed()) {
            val statsNow = System.nanoTime()
            if (statsNow - statsStart >= STATS_INTERVAL_NANOS && pacer.isStreaming()) {
                val secs = (statsNow - statsStart) / 1e9
                val latency = if (sent > 0) {
                    "; drawing to sending %d ms on average, slowest %d ms".format(latencySumUs / sent / 1000, latencyMaxUs / 1000)
                } else {
                    ""
                }
                val settings = tuningInUse
                Log.i(
                    TAG,
                    "${stream.label} out: drew ${framesDrawn.getAndSet(0)} frames and skipped ${framesSkipped.getAndSet(0)} unchanged " +
                        "(limit ${settings.limit.fps} fps, skipping ${if (settings.skipUnchanged) "on" else "off"}), " +
                        "the encoder gave $encoded and $sent went to the car " +
                        "in %.1f s%s; %d ms waiting for the car".format(secs, latency, waitedNanos / 1_000_000),
                )
                statsStart = statsNow
                encoded = 0
                sent = 0
                latencySumUs = 0L
                latencyMaxUs = 0L
                waitedNanos = 0L
            }
            val outIndex = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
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
                if (!isCodecConfig) encoded++

                // Never drop an encoded buffer while streaming: wait until the head
                // unit's credit window has room before submitting to Rust.
                val waitStart = System.nanoTime()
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
                waitedNanos += System.nanoTime() - waitStart
                if (!permitted) {
                    continue
                }

                val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                if (isCodecConfig) {
                    lastCodecConfig = copyBytes(buffer, info.offset, info.size)
                }
                val csd = lastCodecConfig
                val rc = if (!isCodecConfig && isKeyFrame && csd != null &&
                    !videoCodec.startsWithConfig(buffer, info.offset, info.size)
                ) {
                    val merged = ByteBuffer.allocateDirect(csd.size + info.size)
                    merged.put(csd)
                    val src = buffer.duplicate()
                    src.limit(info.offset + info.size)
                    src.position(info.offset)
                    merged.put(src)
                    sessionHandle.submitVideo(
                        stream = stream,
                        buffer = merged,
                        offset = 0,
                        size = merged.capacity(),
                        ptsUs = ptsUs,
                        codecConfig = false,
                    )
                } else {
                    sessionHandle.submitVideo(
                        stream = stream,
                        buffer = buffer,
                        offset = info.offset,
                        size = info.size,
                        ptsUs = ptsUs,
                        codecConfig = isCodecConfig,
                    )
                }
                if (rc == SUBMIT_INVALID) throw IllegalStateException("the core refused an encoded frame")
                if (rc != 0) {
                    Log.i(TAG, "nativeSubmitVideo returned $rc; stopping drain thread")
                    pacer.onClosed()
                    break
                }
                if (!isCodecConfig) {
                    sent++
                    // The pts is the draw time (Compositor.render), on System.nanoTime's clock.
                    val latencyUs = System.nanoTime() / 1000 - ptsUs
                    if (latencyUs in 0..MAX_PLAUSIBLE_LATENCY_US) {
                        latencySumUs += latencyUs
                        latencyMaxUs = maxOf(latencyMaxUs, latencyUs)
                    }
                    onFrameSubmitted(totalFramesSubmitted.incrementAndGet())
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

    private fun teardownActive(compositor: Compositor?, active: ActiveCodec?) {
        if (active == null) return
        active.stopFlag.set(true)
        pacer.signalWake()
        try {
            active.drainThread.join(1_000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try { compositor?.destroyTarget(active.target) } catch (_: Throwable) {}
        try { active.codec.stop() } catch (_: Throwable) {}
        try { active.codec.release() } catch (_: Throwable) {}
        try { active.inputSurface.release() } catch (_: Throwable) {}
        Log.i(TAG, "MediaCodec ${active.config.codec.label} encoder released")
    }

    companion object {
        private const val TAG = "rustauto"
        private const val BASE_BITRATE_BPS = 4_000_000L
        private const val MAX_BITRATE_BPS = 10_000_000L
        // No frame is ever dropped between the encoder and the car, and a
        // keyframe is requested whenever the car gives video focus, so
        // periodic keyframes only add a large frame to push over USB.
        private const val KEY_I_FRAME_INTERVAL_SECS = 60
        private const val DEQUEUE_TIMEOUT_US = 10_000L

        /** What `nativeSubmitVideo` returns for a frame it can't take, rather than a closed session. */
        private const val SUBMIT_INVALID = 2
        private const val STATS_INTERVAL_NANOS = 10_000_000_000L
        private const val MAX_PLAUSIBLE_LATENCY_US = 60_000_000L
    }
}
