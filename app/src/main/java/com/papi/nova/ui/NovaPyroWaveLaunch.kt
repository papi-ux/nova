package com.papi.nova.ui

import com.papi.nova.api.PolarisCapabilities
import com.papi.nova.api.PolarisHdrReadiness
import com.papi.nova.api.launchHdrExpectation
import com.papi.nova.manager.LaunchTopologyEnvelope
import com.papi.nova.manager.StreamSyncManager
import org.json.JSONObject

/** The paired host predicts capture for this launch. The client still checks its actual Surface. */
internal object NovaPyroWaveLaunch {
    const val HDR_CAPTURE_REFUSAL = "pyrowave_hdr_capture_unavailable"

    fun sdrCapture(plan: JSONObject?, app: String, topology: String): PolarisHdrReadiness.Unavailable? {
        if (plan == null || !StreamSyncManager.hasTrustedResolvedProfile(plan) ||
            !LaunchTopologyEnvelope.matches(plan, app, topology, true, false, false)) return null
        val reason = launchHdrExpectation(plan) as? PolarisHdrReadiness.Unavailable ?: return null
        return reason.takeIf { it.reasonCode in setOf("headless_hdr_unavailable", "gamescope_build_not_hdr", "display_not_hdr") }
    }

    fun hostOffers(capture: PolarisCapabilities.CaptureInfo?): Boolean? = when {
        capture?.pyrowaveUnavailable != null -> false
        else -> capture?.codecs?.takeIf { it.isNotEmpty() }?.any { it.equals("pyrowave", ignoreCase = true) }
    }
}
