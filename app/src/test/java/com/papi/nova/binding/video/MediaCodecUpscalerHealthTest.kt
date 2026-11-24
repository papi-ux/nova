package com.papi.nova.binding.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #352: the upscaler's frame bookkeeping and the bounded rules that send a stream back to direct
 * output. Each rule is shown to fire, and shown not to fire on the case it must tolerate.
 */
class MediaCodecUpscalerHealthTest {

    private fun MediaCodecUpscalerFrames.take(timestamp: Long): LongArray? {
        val frame = MediaCodecUpscalerFrames.Frame()
        return if (consume(timestamp, frame)) longArrayOf(frame.releasedNs, frame.targetNs, frame.superseded.toLong()) else null
    }

    @Test fun aLatchedFrameCountsTheFramesItReplacedAndIsDrawnOnce() {
        val frames = MediaCodecUpscalerFrames()
        frames.release(100, 150)
        frames.release(200, 250)
        val newest = frames.release(300, 350)
        assertArrayEquals(longArrayOf(300, 350, 2), frames.take(newest))
        assertNull("the texture can report a frame twice; it is drawn once", frames.take(newest))
        assertNull("an older frame never comes back", frames.take(200))
        assertEquals(0L, frames.oldestPendingNs())
        assertArrayEquals(longArrayOf(400, 0, 0), frames.take(frames.release(400, 0)))
    }

    @Test fun timestampsAreUniqueAndAWrappedQueueStillCountsWhatItLost() {
        val frames = MediaCodecUpscalerFrames()
        var last = 0L
        repeat(100) {
            val timestamp = frames.release(1000, 0)
            assertTrue(timestamp > last)
            last = timestamp
        }
        assertEquals(99L, frames.take(last)!![2])
        assertEquals(0L, frames.oldestPendingNs())
    }

    @Test fun aLongStreamWrapsWithoutInventingDropsOrLosingTargets() {
        val frames = MediaCodecUpscalerFrames()
        for (i in 1 until 10_000) {
            val timestamp = frames.release(i * 1000L, i * 1000L + 500)
            assertEquals(timestamp, frames.oldestPendingNs())
            assertArrayEquals(longArrayOf(timestamp, i * 1000L + 500, 0), frames.take(timestamp))
        }
    }

    @Test fun aFlushForgetsWhatWasWaitingAndAFrameFromBeforeItIsStillDrawn() {
        val frames = MediaCodecUpscalerFrames()
        val before = frames.release(1000, 1100)
        frames.release(2000, 2100)
        frames.discardPending()
        assertEquals("nothing waiting is evidence of a stall any more", 0L, frames.oldestPendingNs())
        // The first frame reaches the texture after the flush: drawn as soon as it can be.
        assertArrayEquals(longArrayOf(before, 0, 0), frames.take(before))
        val after = frames.release(3000, 3100)
        assertArrayEquals(longArrayOf(after, 3100, 0), frames.take(after))
    }

    private val ms = 1_000_000L

    @Test fun theBudgetIsAFrameOfTheSlowerOfStreamAndPanel() {
        assertEquals(60, MediaCodecUpscalerHealth(120, 60).drawRate)
        assertEquals(60, MediaCodecUpscalerHealth(60, 120).drawRate)
        assertEquals(1_000_000_000L / 90, MediaCodecUpscalerHealth(90, 120).frameBudgetNs)
        // Nothing known is 60, never zero.
        assertEquals(60, MediaCodecUpscalerHealth(0, 0).drawRate)
    }

    @Test fun sustainedCostOverBudgetFallsBackButAWarmUpOrABurstDoesNot() {
        val health = MediaCodecUpscalerHealth(60, 60)
        var now = 0L
        // Warm-up frames may be slow: the driver can still be compiling.
        repeat(MediaCodecUpscalerHealth.WARMUP_FRAMES) {
            now += 17 * ms
            health.recordFrame(40 * ms, 0, now)
        }
        assertNull(health.failure)
        // A burst of slow frames, each answered by a quick one, never adds up.
        repeat(50) {
            now += 17 * ms
            health.recordFrame(20 * ms, 0, now)
            now += 17 * ms
            health.recordFrame(5 * ms, 0, now)
        }
        assertNull(health.failure)
        // Sustained: six more slow than quick.
        repeat(MediaCodecUpscalerHealth.SLOW_FRAME_LIMIT - 1) {
            now += 17 * ms
            health.recordFrame(20 * ms, 0, now)
        }
        assertNull(health.failure)
        now += 17 * ms
        health.recordFrame(20 * ms, 0, now)
        assertEquals(MediaCodecUpscalerPolicy.Fallback.SLOW, health.failure)
        val drawn = health.framesDrawn
        health.recordFrame(1 * ms, 0, now + 17 * ms)
        assertEquals("nothing is recorded after a failure", drawn, health.framesDrawn)
    }

    @Test fun aFrameThatNeverCompletesIsAStallWithMoreRoomDuringWarmUp() {
        val health = MediaCodecUpscalerHealth(60, 60)
        val budget = health.frameBudgetNs
        health.checkStall(budget * MediaCodecUpscalerHealth.SLOW_FRAME_LIMIT + 1)
        assertNull("the first frames may wait for a shader compile", health.failure)
        health.checkStall(MediaCodecUpscalerHealth.WARMUP_STALL_NS + 1)
        assertEquals(MediaCodecUpscalerPolicy.Fallback.STALLED, health.failure)

        val warm = MediaCodecUpscalerHealth(60, 60)
        repeat(MediaCodecUpscalerHealth.WARMUP_FRAMES) { warm.recordFrame(5 * ms, 0, it * 17 * ms) }
        warm.checkStall(budget * MediaCodecUpscalerHealth.SLOW_FRAME_LIMIT)
        assertNull(warm.failure)
        warm.checkStall(budget * MediaCodecUpscalerHealth.SLOW_FRAME_LIMIT + 1)
        assertEquals(MediaCodecUpscalerPolicy.Fallback.STALLED, warm.failure)
    }

    @Test fun mostFramesReplacedForTwoSecondsInARowIsAnOverloadButOneSecondIsNot() {
        val health = MediaCodecUpscalerHealth(60, 60)
        var now = 0L
        repeat(MediaCodecUpscalerHealth.WARMUP_FRAMES) {
            now += 17 * ms
            health.recordFrame(5 * ms, 0, now)
        }
        // One bad second: 20 drawn, each replacing two, out of 60 released.
        repeat(20) {
            now += 50 * ms
            health.recordFrame(5 * ms, 2, now)
        }
        assertNull(health.failure)
        // A good second resets the count.
        repeat(60) {
            now += 17 * ms
            health.recordFrame(5 * ms, 0, now)
        }
        assertNull(health.failure)
        repeat(2) {
            repeat(20) {
                now += 50 * ms
                health.recordFrame(5 * ms, 2, now)
            }
        }
        assertEquals(MediaCodecUpscalerPolicy.Fallback.OVERLOADED, health.failure)
        assertTrue(health.framesSuperseded >= 80)
    }

    @Test fun aStreamFasterThanThePanelReplacingFramesIsNotAnOverload() {
        // 120 frames a second onto 60 Hz: every other frame replaced is all the panel could show anyway.
        val health = MediaCodecUpscalerHealth(120, 60)
        var now = 0L
        repeat(MediaCodecUpscalerHealth.WARMUP_FRAMES) {
            now += 17 * ms
            health.recordFrame(5 * ms, 0, now)
        }
        repeat(600) {
            now += 16_666_667L
            health.recordFrame(5 * ms, 1, now)
        }
        assertNull(health.failure)
    }

    @Test fun theFirstFailureIsTheOneKept() {
        val health = MediaCodecUpscalerHealth(60, 60)
        assertTrue(health.fail(MediaCodecUpscalerPolicy.Fallback.SURFACE_CHANGED))
        assertFalse(health.fail(MediaCodecUpscalerPolicy.Fallback.GPU_ERROR))
        assertEquals(MediaCodecUpscalerPolicy.Fallback.SURFACE_CHANGED, health.failure)
    }

    @Test fun theHandoverToGpuCompletionTimeIsARunningAverageThatStartsUnknown() {
        val health = MediaCodecUpscalerHealth(60, 60)
        assertEquals(-1f, health.handoverToGpuDoneMs, 0f)
        health.recordFrame(4 * ms, 0, 0)
        assertEquals(4f, health.handoverToGpuDoneMs, 1e-6f)
        health.recordFrame(14 * ms, 0, 17 * ms)
        assertEquals(5f, health.handoverToGpuDoneMs, 1e-5f)
    }
}
