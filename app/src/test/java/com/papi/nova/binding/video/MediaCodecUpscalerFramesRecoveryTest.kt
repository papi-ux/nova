package com.papi.nova.binding.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A decoder fault is the decoder's, not the upscaler's (#352): a frame whose release threw, or one still
 * owed when the decoder is flushed, stopped, reset or released, is struck from the upscaler's books, so
 * its age can never read as the upscaler falling behind.
 */
class MediaCodecUpscalerFramesRecoveryTest {
    private val ms = 1_000_000L

    private fun MediaCodecUpscalerFrames.take(timestamp: Long): MediaCodecUpscalerFrames.Frame? =
        MediaCodecUpscalerFrames.Frame().takeIf { consume(timestamp, it) }

    @Test fun aReleaseThatThrewIsNotWaitedFor() {
        val frames = MediaCodecUpscalerFrames()
        val stamped = frames.release(10 * ms, 0)
        frames.withdraw(stamped)
        assertEquals(0L, frames.oldestPendingNs())

        // The next frame is not counted as having replaced it.
        val next = frames.release(20 * ms, 0)
        assertEquals(0, frames.take(next)!!.superseded)
    }

    @Test fun withdrawingOneKeepsTheOthersInOrder() {
        val frames = MediaCodecUpscalerFrames(capacity = 4)
        val first = frames.release(1 * ms, 100)
        val second = frames.release(2 * ms, 200)
        val third = frames.release(3 * ms, 300)
        frames.withdraw(second)
        frames.withdraw(999)
        assertEquals(first, frames.oldestPendingNs())
        val drawn = frames.take(third)!!
        assertEquals(300L, drawn.targetNs)
        assertEquals("only the first was replaced", 1, drawn.superseded)
        assertEquals(0L, frames.oldestPendingNs())
    }

    @Test fun aRecoveryClearsWhatWasOwedAndAStallIsNotReported() {
        val health = MediaCodecUpscalerHealth(streamFps = 60, panelHz = 60)
        val frames = MediaCodecUpscalerFrames()
        val owed = frames.release(0, 0)
        // Control: left on the books, a frame the decoder lost reads as a stall 200 ms later.
        val control = MediaCodecUpscalerHealth(streamFps = 60, panelHz = 60)
        for (i in 0 until MediaCodecUpscalerHealth.WARMUP_FRAMES) control.recordFrame(1 * ms, 0, i * ms)
        control.checkStall(200 * ms - owed)
        assertEquals(MediaCodecUpscalerPolicy.Fallback.STALLED, control.failure)

        // The decoder restarts: what it owed is discarded, and nothing is waiting to age.
        for (i in 0 until MediaCodecUpscalerHealth.WARMUP_FRAMES) health.recordFrame(1 * ms, 0, i * ms)
        frames.discardPending()
        assertEquals(0L, frames.oldestPendingNs())
        assertNull(health.failure)

        // A frame already in the texture still draws when it arrives.
        val arrived = frames.take(owed)
        assertTrue(arrived != null)
        assertEquals(0, arrived!!.superseded)
    }
}
