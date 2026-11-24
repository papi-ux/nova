package com.papi.nova.binding.video

import android.media.MediaCodec
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The low-delay drain (#352): a format change it meets is handled where the regular dequeue would
 * handle it, and the drain carries on to the newest buffer; anything else ends it as before.
 */
class MediaCodecUpscalerDrainTest {
    private class Codec(vararg statuses: Int) {
        private val queue = ArrayDeque(statuses.toList())
        val events = ArrayList<String>()
        fun dequeue(): Int = queue.removeFirstOrNull() ?: MediaCodec.INFO_TRY_AGAIN_LATER
        val left: Int get() = queue.size
    }

    private fun drain(codec: Codec): Int = MediaCodecUpscalerDrain.newest(
        dequeue = codec::dequeue,
        onBuffer = { codec.events += "buffer $it" },
        onFormatChanged = { codec.events += "format" },
        drop = { codec.events += "drop $it" },
    )

    /** The drain as it was at 9fdf3608, statement for statement, as a control. */
    private fun previousDrain(codec: Codec): Int {
        var idx = codec.dequeue()
        var last = -1
        while (idx >= 0) {
            if (last >= 0) codec.events += "drop $last"
            last = idx
            codec.events += "buffer $idx"
            idx = codec.dequeue()
        }
        return last
    }

    @Test fun aFormatChangeMetInTheDrainIsHandledAndTheDrainGoesOn() {
        val codec = Codec(3, MediaCodec.INFO_OUTPUT_FORMAT_CHANGED, 4)
        assertEquals(4, drain(codec))
        assertEquals(listOf("buffer 3", "format", "drop 3", "buffer 4"), codec.events)

        val control = Codec(3, MediaCodec.INFO_OUTPUT_FORMAT_CHANGED, 4)
        assertEquals("the previous drain stopped at the change and lost it", 3, previousDrain(control))
        assertEquals(listOf("buffer 3"), control.events)
    }

    @Test fun aFormatChangeBeforeAnyBufferIsHandledOnce() {
        val codec = Codec(MediaCodec.INFO_OUTPUT_FORMAT_CHANGED)
        assertEquals(-1, drain(codec))
        assertEquals(listOf("format"), codec.events)

        val control = Codec(MediaCodec.INFO_OUTPUT_FORMAT_CHANGED)
        previousDrain(control)
        assertEquals("the change the codec reports once was consumed unhandled", emptyList<String>(), control.events)
    }

    @Suppress("DEPRECATION") // INFO_OUTPUT_BUFFERS_CHANGED: a status the drain must still stop at
    @Test fun olderBuffersAreDroppedAndOtherStatusesEndTheDrainAsBefore() {
        val codec = Codec(1, 2, 3, MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED, 9)
        assertEquals(3, drain(codec))
        assertEquals(listOf("buffer 1", "drop 1", "buffer 2", "drop 2", "buffer 3"), codec.events)
        assertEquals("nothing is dequeued after the drain ends", 1, codec.left)

        val control = Codec(1, 2, 3, MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED, 9)
        assertEquals(3, previousDrain(control))
        assertEquals(codec.events, control.events)
    }
}
