package com.papi.nova.binding.video

/**
 * The frames the decoder has handed the upscaler and the upscaler has not drawn yet (#352).
 *
 * The decoder releases each frame into the upscaler's texture with a timestamp from [release], unique
 * and increasing, and remembers when the frame was meant to be shown. The texture keeps only the
 * newest frame it has not handed over, so the upscaler can find, when it picks a frame up, that older
 * ones were replaced before it got to them: [consume] counts those as superseded.
 *
 * Adapted from Nightjar's UpscalingFrameQueue, RamazanKara/nightjar@0659cd2e627e44c5861f287831456cf3ce2d71b9
 * app/src/main/java/com/limelight/binding/video/UpscalingFrameQueue.java (GPL-3.0, sha256
 * 22b0e5022ed677416f1a9bb5cb3e47c8879efa591a31dd14afcdadd1bd308f1e). Nova adds [discardPending] for a
 * decoder flush or restart and [withdraw] for a release that failed, and draws a frame whose timestamp
 * it no longer holds instead of skipping it.
 */
internal class MediaCodecUpscalerFrames(capacity: Int = 64) {

    /** What [consume] found: the frame's release time, when it was meant to show, and what it replaced. */
    class Frame {
        var releasedNs = 0L
        var targetNs = 0L
        var superseded = 0
    }

    private val timestamps = LongArray(capacity)
    private val targets = LongArray(capacity)
    private var head = 0
    private var size = 0
    private var overflow = 0
    private var lastTimestamp = 0L
    private var consumedTimestamp = 0L

    /** The timestamp to release a frame with: now, or one more than the last, whichever is later. */
    @Synchronized
    fun release(nowNs: Long, targetNs: Long): Long {
        if (size == timestamps.size) {
            head = (head + 1) % timestamps.size
            size--
            overflow++
        }
        val tail = (head + size++) % timestamps.size
        lastTimestamp = maxOf(nowNs, lastTimestamp + 1)
        timestamps[tail] = lastTimestamp
        targets[tail] = targetNs
        return lastTimestamp
    }

    /**
     * The frame the texture latched, by its timestamp. False when it is not newer than the last frame
     * drawn: the texture can report one frame more than once. A newer timestamp that is no longer held,
     * a frame released before [discardPending], is still a frame to draw, shown as soon as it can be.
     */
    @Synchronized
    fun consume(timestampNs: Long, frame: Frame): Boolean {
        if (timestampNs <= consumedTimestamp) return false
        var older = 0
        while (older < size && timestamps[(head + older) % timestamps.size] < timestampNs) older++
        val found = older < size && timestamps[(head + older) % timestamps.size] == timestampNs
        frame.releasedNs = timestampNs
        frame.targetNs = if (found) targets[(head + older) % timestamps.size] else 0L
        frame.superseded = older + overflow
        val removed = if (found) older + 1 else older
        head = (head + removed) % timestamps.size
        size -= removed
        overflow = 0
        consumedTimestamp = timestampNs
        return true
    }

    /** When the oldest frame still waiting was released, or 0 if none is. */
    @Synchronized
    fun oldestPendingNs(): Long = if (size == 0) 0L else timestamps[head]

    /**
     * A decoder flush, stop, reset or release throws away frames that were never released, and may
     * drop ones it had released; a frame already in the texture is drawn if it arrives. What was waiting
     * here is no longer evidence of a stall, and a decoder fault is never counted as the upscaler's.
     */
    @Synchronized
    fun discardPending() {
        head = 0
        size = 0
        overflow = 0
    }

    /**
     * A frame [release] stamped that the decoder then failed to hand over, its releaseOutputBuffer
     * having thrown: it never reaches the texture, so it is not waiting, and its age is no stall.
     */
    @Synchronized
    fun withdraw(timestampNs: Long) {
        var at = 0
        while (at < size && timestamps[(head + at) % timestamps.size] != timestampNs) at++
        if (at == size) return
        for (i in at until size - 1) {
            val to = (head + i) % timestamps.size
            val from = (head + i + 1) % timestamps.size
            timestamps[to] = timestamps[from]
            targets[to] = targets[from]
        }
        size--
    }
}
