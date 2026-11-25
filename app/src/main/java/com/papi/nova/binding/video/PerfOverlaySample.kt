package com.papi.nova.binding.video

data class PerfOverlaySample(
    val fps: Double,
    val incomingFps: Double,
    val renderedFps: Double,
    val width: Int,
    val height: Int,
    val codec: String,
    val rttMs: Int,
    val rttVarianceMs: Int,
    val decodeTimeMs: Double,
    val packetLossPct: Double,
    val monotonicTimestampMs: Long = 0L,
    val framesExpected: Long = 0L,
    val framesReceived: Long = 0L,
    val framesRendered: Long = 0L,
    val framesLost: Long = 0L,
    val hostProcessingLatencyMs: Double? = null,
    val sessionGeneration: Long = 0L,
    /** Encoded payload submitted for decoding; excludes earlier frame drops, audio and wire overhead. */
    val receivedVideoPayloadKbps: Double? = null,
    /** Independent native population; never uses the legacy Java frame counters above. */
    val frameSubmission: com.papi.nova.nvstream.jni.NativeFrameSubmissionSnapshot? = null,
    val frameSubmissionProducer: com.papi.nova.nvstream.FrameSubmissionProducer? = null,
    /**
     * The MoonBridge video format this decoder is running, as the session negotiated it: what
     * arrives here, so its 10-bit mask is the stream's measured bit depth (#519). 0 when unknown.
     */
    val videoFormat: Int = 0,
    /**
     * Whether the host's HDR mode is on for this decoder, from the stream's own HDR signal. Null
     * where the renderer has no such signal and its format alone decides, as PyroWave's does.
     */
    val hdrModeEnabled: Boolean? = null,
) {
    /** The legacy rendered fields count accepted present requests for Android PyroWave. */
    val frameOutputSource: String
        get() = frameOutputSource(codec)

    val decodeLatencyAvailable: Boolean
        get() = measuredDecodeLatencyMs(codec, decodeTimeMs) != null

    /** Required numeric wire field: zero is an unknown placeholder when availability is false. */
    val wireDecodeLatencyMs: Double
        get() = measuredDecodeLatencyMs(codec, decodeTimeMs) ?: 0.0

    companion object {
        fun frameOutputSource(codec: String): String {
            val label = codec.trim()
            // The live HUD uses the canonical short label; saved samples use the full name.
            return if (label.equals("pyrowave", ignoreCase = true) || label.equals("pyro", ignoreCase = true)) {
                "present_request"
            } else {
                "renderer_output"
            }
        }

        // This renderer exposes no GPU-completion measurement, including in older saved samples
        // that mislabeled CPU API return time. Non-PyroWave measurements keep their existing meaning.
        fun measuredDecodeLatencyMs(codec: String, ms: Double): Double? =
            ms.takeIf { frameOutputSource(codec) != "present_request" && it.isFinite() && it >= 0.0 }
    }
}
