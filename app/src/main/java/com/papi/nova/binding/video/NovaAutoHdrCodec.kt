package com.papi.nova.binding.video

import android.content.Context
import android.media.MediaCodecInfo
import android.os.Build
import com.papi.nova.preferences.GlPreferences
import com.papi.nova.preferences.PreferenceConfiguration.FormatOption

/**
 * The codec an HDR launch on Video Codec Auto will negotiate, for the host's HDR prediction (#528).
 *
 * Under Auto the codec is not chosen before launch: moonlight-common-c picks it at RTSP DESCRIBE
 * from what this device offers and what the host lists (AV1 if both have it, else HEVC, else
 * H.264). A host answers `expected` only for a named codec, so Play Setup said "checked at launch"
 * for every Auto player. This names the codec when the launch cannot pick another, and nothing
 * otherwise: a wrong name would let the host promise HDR for a codec that will not run.
 *
 * What makes it certain, each mirrored from the code that makes the offer:
 * - Auto offers no AV1. [MediaCodecDecoderRenderer] looks for an AV1 decoder only when Video Codec
 *   is AV1, so the launch picks HEVC wherever both ends have it.
 * - With HDR asked for, the renderer takes the first probable-safe HEVC decoder whether or not it is
 *   on the HEVC allow list, and Game offers HEVC Main10 when that decoder has HEVC Main10 HDR10.
 *   Without Main10 the launch drops HDR, so nothing is named.
 * - The host lists HEVC for an HDR session when its paired serverinfo advertises both HEVC and HEVC
 *   Main10 (`SCM_HEVC` from its SDR offer, `SCM_HEVC_MAIN10` from its HDR offer).
 * - A Space, a per-launch encoder choice or PyroWave changes what the host offers or what Nova
 *   sends, so none of them is predicted.
 */
object NovaAutoHdrCodec {
    /** moonlight-common-c's ServerCodecModeSupport bits for HEVC Main and HEVC Main10. */
    const val SCM_HEVC = 0x0100L
    const val SCM_HEVC_MAIN10 = 0x0200L

    /** What this device's renderer offers for an HDR launch on Auto; null when that cannot be read. */
    data class DeviceOffer(val hevcDecoder: Boolean, val hevcMain10Hdr10: Boolean)

    /**
     * The `codec` for `/optimize`: "hevc" when the launch will negotiate it, else "" (the host then
     * answers `checked_at_launch`). Pure, so every rule above is tested on its own.
     */
    fun predict(
        format: FormatOption?,
        hdrRequested: Boolean,
        sdkInt: Int,
        spaceLaunch: Boolean,
        encoderOverride: Boolean,
        device: DeviceOffer?,
        hostCodecModeSupport: Long?,
    ): String {
        if (format != FormatOption.AUTO) return ""
        // Game asks for HDR on Android 7 and later when Request HDR is on (shouldRequestHdrStream).
        if (!hdrRequested || sdkInt < Build.VERSION_CODES.N) return ""
        if (spaceLaunch || encoderOverride) return ""
        if (device == null || !device.hevcDecoder || !device.hevcMain10Hdr10) return ""
        val host = hostCodecModeSupport ?: return ""
        if ((host and SCM_HEVC) == 0L || (host and SCM_HEVC_MAIN10) == 0L) return ""
        return "hevc"
    }

    /**
     * What the renderer will offer, read the way it reads it: [MediaCodecHelper.findProbableSafeDecoder]
     * for HEVC with the stability preference the launch will set. Null when the decoder helper would
     * be initialized here with a GL renderer Game might not use (none saved for this build of the OS),
     * or when the codec list cannot be read.
     */
    fun deviceOffer(context: Context, preferStability: Boolean): DeviceOffer? {
        val gl = GlPreferences.readPreferences(context)
        if (gl.glRenderer.isEmpty() || gl.savedFingerprint != Build.FINGERPRINT) return null
        return runCatching {
            // Once per process; Game makes the same call with the same saved renderer.
            MediaCodecHelper.initialize(context, gl.glRenderer)
            val decoder = MediaCodecHelper.findProbableSafeDecoder("video/hevc", -1, preferStability)
                ?: return@runCatching DeviceOffer(hevcDecoder = false, hevcMain10Hdr10 = false)
            DeviceOffer(hevcDecoder = true, hevcMain10Hdr10 = hasHevcMain10Hdr10(decoder))
        }.getOrNull()
    }

    /** [MediaCodecDecoderRenderer.isHevcMain10Hdr10Supported], for a decoder not yet opened. */
    internal fun hasHevcMain10Hdr10(decoder: MediaCodecInfo): Boolean =
        decoder.getCapabilitiesForType("video/hevc").profileLevels.any {
            it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
        }
}
