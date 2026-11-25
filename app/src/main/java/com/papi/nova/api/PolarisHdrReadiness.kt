package com.papi.nova.api

import com.papi.nova.shared.polaris.contract.PolarisV1
import org.json.JSONObject

/**
 * Polaris's answer, before a launch, to whether HDR will happen (Polaris #776, Nova #519).
 *
 * The host gives it in two places with one shape: `hdr_hint` on each row of the mode list, a
 * prediction for that mode as the host is set up, and `hdr_expectation` in the `/optimize` answer,
 * for one launch of one game on this device. Neither says anything about this device's screen, its
 * decoder or 4:4:4. A missing object, or a state this client does not know, is [Unknown]: hosts
 * older than #776 send neither.
 */
sealed interface PolarisHdrReadiness {
    /** The host's evidence says this route carries HDR10 on its side. The launch checks again. */
    data object Expected : PolarisHdrReadiness

    /** The host can tell only once the stream starts. The common honest answer, not a failure. */
    data object CheckedAtLaunch : PolarisHdrReadiness

    /** HDR will not happen, for [reasonCode]. [message] is the host's own sentence for it. */
    data class Unavailable(val reasonCode: String, val message: String) : PolarisHdrReadiness

    /** An older host, or an answer this client cannot read. */
    data object Unknown : PolarisHdrReadiness
}

/** One readiness object, `hdr_hint` or `hdr_expectation`, which Polaris writes with one serializer. */
internal fun parseHdrReadiness(readiness: JSONObject?): PolarisHdrReadiness {
    if (readiness == null) return PolarisHdrReadiness.Unknown
    return when ((readiness.opt(PolarisV1.HdrExpectation.STATE) as? String)?.trim()) {
        "expected" -> PolarisHdrReadiness.Expected
        "checked_at_launch" -> PolarisHdrReadiness.CheckedAtLaunch
        "unavailable" -> PolarisHdrReadiness.Unavailable(
            reasonCode = (readiness.opt(PolarisV1.HdrExpectation.REASON_CODE) as? String)?.trim().orEmpty().take(96),
            // One sentence for a code this client does not know, shown as it came, on one line.
            message = (readiness.opt(PolarisV1.HdrExpectation.MESSAGE) as? String).orEmpty()
                .replace(Regex("[\\r\\n\\t]+"), " ")
                .trim()
                .take(320),
        )
        else -> PolarisHdrReadiness.Unknown
    }
}

/** What the `/optimize` answer predicts for this launch. */
internal fun launchHdrExpectation(optimization: JSONObject?): PolarisHdrReadiness =
    parseHdrReadiness(optimization?.optJSONObject(PolarisV1.Optimization.HDR_EXPECTATION))

/** What a mode row predicts for that mode as the host is set up, for any device or game. */
internal fun modeHdrHint(mode: JSONObject): PolarisHdrReadiness =
    parseHdrReadiness(mode.optJSONObject(PolarisV1.ClientSettingsModeOption.HDR_HINT))

/**
 * The `codec` an `/optimize` question names for [format], the codec this device's own setting or
 * this game's choice sends. Auto names none: the host negotiates it at launch, and its answer for
 * one codec says nothing about another, so it is never `expected` without one.
 */
internal fun hdrQueryCodec(format: com.papi.nova.preferences.PreferenceConfiguration.FormatOption?): String = when (format) {
    com.papi.nova.preferences.PreferenceConfiguration.FormatOption.FORCE_HEVC -> "hevc"
    com.papi.nova.preferences.PreferenceConfiguration.FormatOption.FORCE_AV1 -> "av1"
    com.papi.nova.preferences.PreferenceConfiguration.FormatOption.FORCE_H264 -> "h264"
    com.papi.nova.preferences.PreferenceConfiguration.FormatOption.FORCE_PYROWAVE -> "pyrowave"
    else -> ""
}
