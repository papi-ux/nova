package com.papi.nova.binding.video

import android.app.Activity
import android.graphics.Point
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import androidx.annotation.StringRes
import com.papi.nova.BuildConfig
import com.papi.nova.R
import com.papi.nova.nvstream.jni.MoonBridge
import com.papi.nova.preferences.PreferenceConfiguration

/**
 * Whether a MediaCodec stream is upscaled on the GPU by FSR 1 or SGSR 1 (#352), and the size of the
 * buffer it is drawn into.
 *
 * MediaCodec normally writes each frame straight into the stream's surface, whose buffer Game pins to
 * the stream's size, and the compositor scales it to the screen. A spatial upscaler can only add
 * detail in a buffer bigger than the frame, so an eligible session asks Game for a buffer the size of
 * the output, the decoder writes into a texture instead, and [MediaCodecGlesUpscaler] draws that
 * texture into the buffer with the chosen filter. The renderer checks the same conditions again
 * against the stream and the window it gets, and anything it cannot meet sends the stream back to
 * direct output with the reason logged.
 *
 * The decision mirrors [PyroWaveScalerPolicy]'s and reuses its geometry, the same fit size and the
 * same aspect guard, so both upscalers ask Game for the same buffer in the same situations. Off by
 * default, and ignored outside builds with experimental codecs until its pictures, colour, latency
 * and power have been measured on devices.
 */
object MediaCodecUpscalerPolicy {

    /**
     * The error a session ends with when an upscaler's hold on the stream's surface cannot be confirmed
     * released, so no decoder may write into it (#352). Game shows it as the connection's error code.
     */
    const val ERROR_OUTPUT_UNRELEASED = -352

    /** The player's choice, as the preference stores it. */
    enum class Mode(val preference: String, val label: String) {
        OFF("off", "off"),
        FSR1("fsr1", "FSR 1"),
        SGSR1("sgsr1", "SGSR 1"),
        ;

        companion object {
            /** An unknown or missing value is off: an upscaler is never chosen by accident. */
            fun fromPreference(value: String?): Mode = entries.firstOrNull { it.preference == value } ?: OFF
        }
    }

    /** Why a session does or does not ask for an output-size buffer. */
    enum class Reason {
        ELIGIBLE,

        /** Game never decided for this session, or could not: nothing was asked and nothing resized. */
        NOT_EVALUATED,
        DISABLED,
        NOT_EXPERIMENTAL_BUILD,

        /** PyroWave has its own upscaler in its own renderer (#304); this one is for MediaCodec. */
        PYROWAVE,
        HDR_OR_10BIT,
        FILL_MODE,
        NOT_UPSCALING,
        ASPECT_MISMATCH,
    }

    /**
     * Why a session that asked was drawn directly after all. The first one wins and the session keeps
     * direct output to its end: an upscaler is never rebuilt behind the player's back.
     */
    enum class Fallback {
        /** The negotiated format is not 8-bit H.264, HEVC or AV1. */
        STREAM_FORMAT,

        /** The decoder was given the stream turned on its side, which the texture transform owns. */
        ROTATED_DECODE,

        /**
         * The texture's transform is not one AOSP's formula explains, so its texels cannot be found
         * exactly ([MediaCodecUpscalerTextureTransform]): a rotation, or a crop it cannot account for.
         */
        TEXTURE_TRANSFORM,

        /** The stream is not the size Game sized the buffer for. */
        STREAM_SIZE,

        /** The window's buffer is not the output-size buffer that was asked for. */
        SURFACE_SIZE,

        /** No GLES 3 external texture sampling, or no window surface with an 8-bit colour buffer. */
        UNSUPPORTED,
        SHADER_FAILED,
        INIT_FAILED,
        INIT_TIMEOUT,

        /** The decoder refused to write into the texture's surface. */
        CONFIGURE_FAILED,

        /** The decoder reported HDR or 10-bit output after all. */
        OUTPUT_FORMAT,

        /** The decoder reported a frame size other than the one the upscaler was built for. */
        OUTPUT_SIZE_CHANGED,

        /** The host switched HDR on during the session. */
        HDR_MODE,

        /** The window's buffer changed size during the session. */
        SURFACE_CHANGED,

        /** Measured frame cost stayed over the frame budget. */
        SLOW,

        /** A frame was neither completed nor picked up within several frame budgets. */
        STALLED,

        /** Most of the frames the decoder handed over were replaced before they could be drawn. */
        OVERLOADED,
        GPU_ERROR,
    }

    /**
     * What a session asks for, decided once before its surface is sized.
     *
     * @property bufferWidth the buffer an eligible session asks for; the frame size otherwise
     * @property windowWidth the window it was decided against, as it was then; 0 when none was read
     */
    data class Decision(
        val mode: Mode,
        val reason: Reason,
        val frameWidth: Int,
        val frameHeight: Int,
        val bufferWidth: Int,
        val bufferHeight: Int,
        val stretch: Boolean = false,
        val windowWidth: Int = 0,
        val windowHeight: Int = 0,
    ) {
        val requested: Boolean
            get() = reason == Reason.ELIGIBLE && mode != Mode.OFF

        companion object {
            /** A session that never asked, such as one whose surface was not sized by Game. */
            fun notRequested(reason: Reason = Reason.NOT_EVALUATED) = Decision(Mode.OFF, reason, 0, 0, 0, 0)
        }
    }

    /**
     * The decision itself, with nothing read from the device, so every case can be tested.
     *
     * @param mode the player's setting
     * @param experimentalBuild whether this build offers experimental codecs at all
     * @param pyrowave whether this session asks for PyroWave, which never decodes through MediaCodec
     * @param hdrRequested whether this session offers the ten bit formats
     * @param frameWidth the stream's width, the size of each decoded frame
     * @param windowWidth the window's width in physical pixels
     */
    fun decide(
        mode: Mode,
        experimentalBuild: Boolean,
        pyrowave: Boolean,
        hdrRequested: Boolean,
        scaleMode: PreferenceConfiguration.ScaleMode?,
        frameWidth: Int,
        frameHeight: Int,
        windowWidth: Int,
        windowHeight: Int,
    ): Decision {
        val refused = { reason: Reason ->
            Decision(mode, reason, frameWidth, frameHeight, frameWidth, frameHeight, false, windowWidth, windowHeight)
        }
        if (!experimentalBuild) return refused(Reason.NOT_EXPERIMENTAL_BUILD)
        if (mode == Mode.OFF) return refused(Reason.DISABLED)
        if (pyrowave) return refused(Reason.PYROWAVE)
        if (hdrRequested) return refused(Reason.HDR_OR_10BIT)
        val scale = scaleMode ?: PreferenceConfiguration.ScaleMode.FIT
        if (scale == PreferenceConfiguration.ScaleMode.FILL) return refused(Reason.FILL_MODE)
        if (frameWidth <= 0 || frameHeight <= 0 || windowWidth <= 0 || windowHeight <= 0) {
            return refused(Reason.NOT_UPSCALING)
        }

        // PyroWave's arithmetic: the view StreamContainer measures when the view fills the window.
        val (bufferWidth, bufferHeight) =
            PyroWaveScalerPolicy.outputSize(scale, frameWidth, frameHeight, windowWidth, windowHeight)
        if (bufferWidth <= frameWidth || bufferHeight <= frameHeight) return refused(Reason.NOT_UPSCALING)
        val stretch = scale == PreferenceConfiguration.ScaleMode.STRETCH
        if (!stretch && !PyroWaveScalerPolicy.aspectMatches(frameWidth, frameHeight, bufferWidth, bufferHeight)) {
            return refused(Reason.ASPECT_MISMATCH)
        }
        return Decision(mode, Reason.ELIGIBLE, frameWidth, frameHeight, bufferWidth, bufferHeight, stretch, windowWidth, windowHeight)
    }

    /**
     * What the renderer makes of an eligible decision once it knows the stream it decodes: null to
     * build the upscaler, or the reason to draw directly. Only 8-bit H.264, HEVC and AV1 decoded at the
     * size Game sized the buffer for, the right way up, are upscaled.
     */
    fun admit(
        decision: Decision,
        videoFormat: Int,
        decoderWidth: Int,
        decoderHeight: Int,
        invertedDecode: Boolean,
    ): Fallback? {
        val codecs = MoonBridge.VIDEO_FORMAT_MASK_H264 or MoonBridge.VIDEO_FORMAT_MASK_H265 or
            MoonBridge.VIDEO_FORMAT_MASK_AV1
        if (videoFormat and MoonBridge.VIDEO_FORMAT_MASK_PYROWAVE != 0 ||
            videoFormat and MoonBridge.VIDEO_FORMAT_MASK_10BIT != 0 ||
            videoFormat and codecs == 0
        ) {
            return Fallback.STREAM_FORMAT
        }
        if (invertedDecode) return Fallback.ROTATED_DECODE
        if (decoderWidth != decision.frameWidth || decoderHeight != decision.frameHeight) return Fallback.STREAM_SIZE
        return null
    }

    /**
     * The picture size a decoder output format describes: the crop rectangle when it has one, which
     * is the visible frame, and the buffer size otherwise.
     */
    fun visibleSize(width: Int, height: Int, cropLeft: Int?, cropTop: Int?, cropRight: Int?, cropBottom: Int?): Pair<Int, Int> {
        val visibleWidth = if (cropLeft != null && cropRight != null) cropRight - cropLeft + 1 else width
        val visibleHeight = if (cropTop != null && cropBottom != null) cropBottom - cropTop + 1 else height
        return visibleWidth to visibleHeight
    }

    /**
     * Whether a decoder output format can still go through the upscaler: null if it can, or why not.
     * HDR transfer or a 10-bit colour format is refused even when the session negotiated 8-bit, since
     * this path only ever writes an 8-bit SDR buffer, and a different picture size is refused because
     * the filter's constants were made for the first one.
     */
    fun outputFormatRefusal(
        frameWidth: Int,
        frameHeight: Int,
        visibleWidth: Int,
        visibleHeight: Int,
        colorTransfer: Int?,
        colorFormat: Int?,
    ): Fallback? {
        if (colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 || colorTransfer == MediaFormat.COLOR_TRANSFER_HLG) {
            return Fallback.OUTPUT_FORMAT
        }
        if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010) return Fallback.OUTPUT_FORMAT
        if (visibleWidth != frameWidth || visibleHeight != frameHeight) return Fallback.OUTPUT_SIZE_CHANGED
        return null
    }

    /**
     * The sentence the Stats Overlay gives for a session that chose an upscaler and is drawn directly,
     * or null when there is nothing to explain: the player turned it off, or this build hides it.
     */
    @StringRes
    fun reasonText(reason: Reason, fallback: Fallback?): Int? {
        if (fallback != null) {
            return when (fallback) {
                Fallback.STREAM_FORMAT, Fallback.OUTPUT_FORMAT, Fallback.HDR_MODE -> R.string.mediacodec_upscaling_reason_hdr
                Fallback.ROTATED_DECODE -> R.string.mediacodec_upscaling_reason_rotated
                Fallback.TEXTURE_TRANSFORM -> R.string.mediacodec_upscaling_reason_transform
                Fallback.STREAM_SIZE, Fallback.SURFACE_SIZE -> R.string.mediacodec_upscaling_reason_not_prepared
                Fallback.UNSUPPORTED, Fallback.SHADER_FAILED, Fallback.INIT_FAILED, Fallback.INIT_TIMEOUT,
                Fallback.CONFIGURE_FAILED -> R.string.mediacodec_upscaling_reason_gpu_check
                Fallback.OUTPUT_SIZE_CHANGED, Fallback.SURFACE_CHANGED -> R.string.mediacodec_upscaling_reason_size_changed
                Fallback.SLOW, Fallback.STALLED, Fallback.OVERLOADED -> R.string.mediacodec_upscaling_reason_fell_behind
                Fallback.GPU_ERROR -> R.string.mediacodec_upscaling_reason_gpu_error
            }
        }
        return when (reason) {
            Reason.ELIGIBLE, Reason.DISABLED, Reason.NOT_EXPERIMENTAL_BUILD -> null
            Reason.NOT_EVALUATED -> R.string.mediacodec_upscaling_reason_not_prepared
            Reason.PYROWAVE -> R.string.mediacodec_upscaling_reason_pyrowave
            Reason.HDR_OR_10BIT -> R.string.mediacodec_upscaling_reason_hdr
            Reason.FILL_MODE -> R.string.mediacodec_upscaling_reason_fill
            Reason.NOT_UPSCALING -> R.string.mediacodec_upscaling_reason_screen_size
            Reason.ASPECT_MISMATCH -> R.string.mediacodec_upscaling_reason_aspect
        }
    }

    /**
     * One log line for the session: what was asked, why, and what the renderer did. [unreleased] when an
     * upscaler's release of the stream's surface was not confirmed: then nothing was drawn directly.
     */
    fun describe(decision: Decision, active: Boolean, fallback: Fallback?, unreleased: Boolean = false): String {
        // The window as it was when the decision was made, which a later rotation does not change.
        val window = if (decision.windowWidth > 0 && decision.windowHeight > 0) {
            " for a ${decision.windowWidth}x${decision.windowHeight} window at the start"
        } else {
            ""
        }
        val asked = if (decision.requested) {
            "asked for ${decision.mode.label} (${if (decision.stretch) "stretch" else "fit"}) from " +
                "${decision.frameWidth}x${decision.frameHeight} into ${decision.bufferWidth}x${decision.bufferHeight}$window"
        } else {
            "kept the stream-size buffer (${decision.reason})$window"
        }
        val did = when {
            unreleased -> "stream surface not confirmed released (${fallback ?: "unknown"}); the session fails"
            active -> "${decision.mode.label} active"
            fallback != null -> "direct output ($fallback)"
            else -> "direct output"
        }
        return "MediaCodec upscaler: $asked; renderer $did"
    }

    /**
     * The decision for the session Game is starting, read from its preferences and window.
     *
     * The window is read once, in physical pixels, when Game sizes the stream's surface while it is being
     * created: before the view is measured and before an orientation Game asks for has taken effect, the
     * same reading [PyroWaveScalerPolicy.forSession] makes. So a phone held upright when a landscape
     * stream starts is decided against the upright window, usually as [Reason.NOT_UPSCALING], and
     * nothing is decided again when the device turns: the buffer keeps its size for the session and the
     * compositor scales it into the new view. Fit also takes the whole window, so a view kept clear of a
     * display cutout can be smaller than the buffer. The renderer's own check against the window surface
     * it gets decides whether an eligible session is upscaled.
     */
    fun forSession(
        activity: Activity,
        prefConfig: PreferenceConfiguration,
        hdrRequested: Boolean,
        frameWidth: Int,
        frameHeight: Int,
    ): Decision {
        val (windowWidth, windowHeight) = windowBounds(activity)
        return decide(
            mode = prefConfig.mediaCodecUpscaling,
            experimentalBuild = BuildConfig.EXPERIMENTAL_CODECS,
            pyrowave = prefConfig.videoFormat == PreferenceConfiguration.FormatOption.FORCE_PYROWAVE,
            hdrRequested = hdrRequested,
            scaleMode = prefConfig.videoScaleMode,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            windowWidth = windowWidth,
            windowHeight = windowHeight,
        )
    }

    private fun windowBounds(activity: Activity): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.windowManager.currentWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            val size = Point()
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.getRealSize(size)
            size.x to size.y
        }
}
