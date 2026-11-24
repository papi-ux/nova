package com.papi.nova.binding.video

import android.media.MediaCodec

/**
 * The low-delay drain of MediaCodecDecoderRenderer, apart from the codec so it can be tested (#352).
 *
 * MediaCodec reports [MediaCodec.INFO_OUTPUT_FORMAT_CHANGED] once, from whichever dequeue meets it. The
 * drain used to end on any status, so a change it met never reached the regular dequeue's handler, and
 * the upscaler's output-format admission never ran in that pacing mode. A change met here goes to the
 * same handler and the drain carries on; any other status ends it, as before.
 */
internal object MediaCodecUpscalerDrain {
    /**
     * Dequeues until no buffer is ready and returns the newest output buffer, or -1. Each buffer goes to
     * [onBuffer] as it is dequeued, while its info is current, and each older one is then passed to
     * [drop]; a format change goes to [onFormatChanged] when it is met.
     */
    inline fun newest(
        dequeue: () -> Int,
        onBuffer: (Int) -> Unit,
        onFormatChanged: () -> Unit,
        drop: (Int) -> Unit,
    ): Int {
        var last = -1
        while (true) {
            val index = dequeue()
            when {
                index >= 0 -> {
                    if (last >= 0) drop(last)
                    last = index
                    onBuffer(index)
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormatChanged()
                else -> return last
            }
        }
    }
}
