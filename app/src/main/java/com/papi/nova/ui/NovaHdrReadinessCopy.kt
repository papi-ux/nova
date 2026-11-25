package com.papi.nova.ui

import com.papi.nova.R
import com.papi.nova.api.PolarisHdrReadiness

/**
 * What Play Setup says about the host's HDR prediction (Nova #519), in the player's language.
 *
 * The host answers in its own codes (Polaris `docs/hdr-readiness.md`). A code Nova knows is said in
 * Nova's words; one it does not know is said in the host's own sentence, so a reason Polaris adds
 * later still reads. Every prediction is the host's side only: this device's screen and decoder are
 * checked when the stream starts, and the HUD shows what ran.
 */
data class NovaHdrReadinessLine(
    val value: String,
    val detail: String,
    val tone: NovaHdrReadinessTone,
)

/** How the HDR fact's value reads: plain, good news, or a warning that what was asked will not happen. */
enum class NovaHdrReadinessTone { PLAIN, GOOD, WARN }

/** The HDR fact on the plan's page: what the host expects for this launch, and why. */
internal fun novaHdrReadinessLine(
    text: NovaLaunchProfileText,
    readiness: PolarisHdrReadiness,
    /** This device's own Request HDR setting; null when the caller does not know it. */
    clientAskedHdr: Boolean?,
): NovaHdrReadinessLine {
    val notRequested = NovaHdrReadinessLine(
        value = text.get(R.string.nova_hdr_readiness_not_requested),
        detail = text.get(R.string.nova_launch_plan_preset_hdr_off),
        tone = NovaHdrReadinessTone.PLAIN,
    )
    // This device not asking is a fact here, whatever the host is, and an older host says nothing.
    if (clientAskedHdr == false) return notRequested
    return when (readiness) {
        PolarisHdrReadiness.Expected -> NovaHdrReadinessLine(
            value = text.get(R.string.nova_hdr_readiness_expected),
            detail = text.get(R.string.nova_hdr_readiness_expected_detail),
            tone = NovaHdrReadinessTone.GOOD,
        )
        PolarisHdrReadiness.CheckedAtLaunch -> NovaHdrReadinessLine(
            value = text.get(R.string.nova_hdr_readiness_checked_at_launch),
            detail = text.get(R.string.nova_hdr_readiness_checked_at_launch_detail),
            tone = NovaHdrReadinessTone.PLAIN,
        )
        is PolarisHdrReadiness.Unavailable -> if (readiness.reasonCode == HDR_NOT_REQUESTED) {
            notRequested
        } else {
            NovaHdrReadinessLine(
                value = text.get(R.string.nova_hdr_readiness_unavailable),
                detail = novaHdrReasonText(text, readiness.reasonCode, readiness.message),
                tone = NovaHdrReadinessTone.WARN,
            )
        }
        PolarisHdrReadiness.Unknown -> NovaHdrReadinessLine(
            value = text.get(R.string.nova_hdr_readiness_unknown),
            detail = text.get(R.string.nova_hdr_readiness_unknown_detail),
            tone = NovaHdrReadinessTone.PLAIN,
        )
    }
}

/**
 * The HDR part of the plan's line, or null when the host gave no prediction and the line keeps
 * saying what the host resolved. "HDR" alone promised HDR on routes that cannot carry it, Private
 * Stream first of all.
 */
internal fun novaHdrPlanPart(
    text: NovaLaunchProfileText,
    readiness: PolarisHdrReadiness,
    clientAskedHdr: Boolean?,
): String? {
    if (readiness == PolarisHdrReadiness.Unknown) return null
    val notRequested = clientAskedHdr == false ||
        (readiness as? PolarisHdrReadiness.Unavailable)?.reasonCode == HDR_NOT_REQUESTED
    return text.get(
        when {
            notRequested -> R.string.nova_launch_plan_sdr_not_requested
            readiness == PolarisHdrReadiness.Expected -> R.string.nova_launch_plan_hdr
            readiness == PolarisHdrReadiness.CheckedAtLaunch -> R.string.nova_launch_plan_hdr_checked_at_launch
            else -> R.string.nova_launch_plan_sdr_hdr_unavailable
        },
    )
}

/**
 * What one mode's hint says, for Where It Runs while that mode has focus. Blank for an older host,
 * which predicts nothing. The hint assumes an HDR request, so a caller whose device does not ask
 * for HDR shows none.
 */
internal fun novaModeHdrLine(text: NovaLaunchProfileText, hint: PolarisHdrReadiness): String = when (hint) {
    PolarisHdrReadiness.Expected -> text.get(R.string.nova_hdr_mode_expected)
    PolarisHdrReadiness.CheckedAtLaunch -> text.get(R.string.nova_hdr_mode_checked_at_launch)
    is PolarisHdrReadiness.Unavailable ->
        text.get(R.string.nova_hdr_mode_unavailable, novaHdrReasonText(text, hint.reasonCode, hint.message))
    PolarisHdrReadiness.Unknown -> ""
}

/** Why the host does not expect HDR: Nova's words for a code it knows, else the host's own. */
internal fun novaHdrReasonText(text: NovaLaunchProfileText, reasonCode: String, message: String): String {
    val known = when (reasonCode) {
        "worker_media_contract" -> R.string.nova_hdr_reason_worker_media_contract
        "mode_unavailable" -> R.string.nova_hdr_reason_mode_unavailable
        HDR_NOT_REQUESTED -> R.string.nova_launch_plan_preset_hdr_off
        "client_profile_hdr_disabled" -> R.string.nova_hdr_reason_client_profile_hdr_disabled
        "paired_device_hdr_unsupported" -> R.string.nova_hdr_reason_paired_device_hdr_unsupported
        "codec_hdr_unsupported" -> R.string.nova_hdr_reason_codec_hdr_unsupported
        "headless_hdr_unavailable" -> R.string.nova_hdr_reason_headless_hdr_unavailable
        "desktop_hdr_requires_kms" -> R.string.nova_hdr_reason_desktop_hdr_requires_kms
        "kms_permission_missing" -> R.string.nova_hdr_reason_kms_permission_missing
        "display_not_hdr" -> R.string.nova_hdr_reason_display_not_hdr
        "hdr_metadata_missing" -> R.string.nova_hdr_reason_hdr_metadata_missing
        "encoder_offers_no_hdr" -> R.string.nova_hdr_reason_encoder_offers_no_hdr
        "gamescope_build_not_hdr" -> R.string.nova_hdr_reason_gamescope_build_not_hdr
        else -> null
    }
    return when {
        known != null -> text.get(known)
        message.isNotBlank() -> message
        else -> text.get(R.string.nova_hdr_reason_other)
    }
}

private const val HDR_NOT_REQUESTED = "hdr_not_requested"
