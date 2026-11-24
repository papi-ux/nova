package com.papi.nova.binding.video

import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil

/**
 * Whether the upscaler keeps up, and the first reason it stopped (#352).
 *
 * Each drawn frame reports its hand-over-to-GPU-completion time: from the decoder releasing it into the
 * texture to the GPU completing its upscaled draw, as the upscaler's thread sees it. That includes the
 * hand-over, any wait behind the previous draw, the draw, the swap call, GPU queueing behind other
 * work and up to one polling interval. It is an estimate of how long the upscaler holds a frame, not
 * the pass's GPU time alone, and not a scanout or end-to-end latency measurement. Three bounded rules
 * send the stream back to direct output:
 *
 * - [MediaCodecUpscalerPolicy.Fallback.SLOW]: after [WARMUP_FRAMES], frames whose hand-over-to-completion
 *   time is over the budget outnumber frames comfortably under it by [SLOW_FRAME_LIMIT]. A frame that
 *   waited behind the previous one counts with its wait; one late frame is not enough on its own.
 * - [MediaCodecUpscalerPolicy.Fallback.STALLED]: one frame takes longer than [SLOW_FRAME_LIMIT] budgets,
 *   or than [WARMUP_STALL_NS] while warming up, when a driver may still be compiling the shaders.
 * - [MediaCodecUpscalerPolicy.Fallback.OVERLOADED]: for [OVERLOAD_WINDOWS] one-second windows in a row,
 *   fewer than half of the frames that could have been drawn were, the rest replaced in the texture
 *   before the upscaler got to them.
 *
 * The budget is one frame of whichever is slower, the stream or the panel. The warm-up, the
 * hysteresis and the stall rule follow Nightjar's UpscalingPolicy,
 * RamazanKara/nightjar@0659cd2e627e44c5861f287831456cf3ce2d71b9
 * app/src/main/java/com/limelight/binding/video/UpscalingPolicy.java (GPL-3.0, sha256
 * b57d15bdd5f99a09864838207075ca923a5dbf4b38897c61bfda349ff9aeea01); the overload rule is Nova's.
 */
internal class MediaCodecUpscalerHealth(streamFps: Int, panelHz: Int) {
    /** One frame of the slower of the stream and the panel. */
    val drawRate: Int = maxOf(1, minOf(streamFps.takeIf { it > 0 } ?: 60, panelHz.takeIf { it > 0 } ?: 60))
    val frameBudgetNs: Long = 1_000_000_000L / drawRate

    private val failureRef = AtomicReference<MediaCodecUpscalerPolicy.Fallback?>(null)

    /** The first reason the upscaler stopped, or null while it runs. */
    val failure: MediaCodecUpscalerPolicy.Fallback?
        get() = failureRef.get()

    @Volatile private var warmup = WARMUP_FRAMES
    private var slowFrames = 0
    private var windowStartNs = 0L
    private var windowDrawn = 0
    private var windowSuperseded = 0
    private var overloadedWindows = 0

    @Volatile var framesDrawn = 0L
        private set

    @Volatile var framesSuperseded = 0L
        private set

    /**
     * A running average of the hand-over-to-GPU-completion time, in milliseconds, or -1 before the
     * first frame.
     */
    @Volatile var handoverToGpuDoneMs = -1f
        private set

    /** Records the first reason only; true if this call was it. */
    fun fail(reason: MediaCodecUpscalerPolicy.Fallback): Boolean = failureRef.compareAndSet(null, reason)

    /**
     * One drawn frame: its hand-over-to-GPU-completion time, how many frames it replaced, and when its
     * draw completed.
     */
    fun recordFrame(handoverToDoneNs: Long, superseded: Int, nowNs: Long) {
        if (failure != null) return
        framesDrawn++
        framesSuperseded += superseded
        val ms = handoverToDoneNs / 1_000_000f
        handoverToGpuDoneMs = if (handoverToGpuDoneMs < 0) ms else handoverToGpuDoneMs + 0.1f * (ms - handoverToGpuDoneMs)

        if (warmup > 0) {
            warmup--
            windowStartNs = nowNs
            return
        }
        // A good frame must be comfortably under budget to erase a slow one.
        if (handoverToDoneNs > frameBudgetNs) {
            slowFrames++
        } else if (handoverToDoneNs < frameBudgetNs * 3 / 4) {
            slowFrames = maxOf(0, slowFrames - 1)
        }
        if (slowFrames >= SLOW_FRAME_LIMIT) {
            fail(MediaCodecUpscalerPolicy.Fallback.SLOW)
            return
        }
        checkStall(handoverToDoneNs)

        windowDrawn++
        windowSuperseded += superseded
        val elapsedNs = nowNs - windowStartNs
        if (elapsedNs >= 1_000_000_000L) {
            val released = windowDrawn + windowSuperseded
            val drawable = minOf(released, ceil(drawRate * elapsedNs / 1e9).toInt())
            overloadedWindows = if (windowDrawn * 2 < drawable) overloadedWindows + 1 else 0
            if (overloadedWindows >= OVERLOAD_WINDOWS) fail(MediaCodecUpscalerPolicy.Fallback.OVERLOADED)
            windowStartNs = nowNs
            windowDrawn = 0
            windowSuperseded = 0
        }
    }

    /** A frame that has been in flight for this long without completing, or waiting to be picked up. */
    fun checkStall(elapsedNs: Long) {
        val limitNs = if (warmup > 0) maxOf(WARMUP_STALL_NS, frameBudgetNs * SLOW_FRAME_LIMIT) else frameBudgetNs * SLOW_FRAME_LIMIT
        if (elapsedNs > limitNs) fail(MediaCodecUpscalerPolicy.Fallback.STALLED)
    }

    companion object {
        const val WARMUP_FRAMES = 8
        const val SLOW_FRAME_LIMIT = 6
        const val OVERLOAD_WINDOWS = 2
        const val WARMUP_STALL_NS = 1_000_000_000L
    }
}
