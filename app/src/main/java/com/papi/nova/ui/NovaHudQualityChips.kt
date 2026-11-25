package com.papi.nova.ui

import androidx.compose.runtime.Immutable
import com.papi.nova.api.PolarisSessionStatus
import com.papi.nova.binding.video.sourcetime.PresentationTruth
import com.papi.nova.nvstream.jni.MoonBridge
import kotlin.math.roundToInt

/** A short fact the stream is running with, and the sentence a screen reader says for it. */
@Immutable
data class NovaHudQualityChip(val label: String, val description: String)

/**
 * What this device's decoder is running: the MoonBridge [videoFormat] the session negotiated, and
 * the host's HDR mode signal where the renderer has one ([hdrModeEnabled], null for PyroWave, whose
 * format alone decides).
 */
@Immutable
data class NovaDecodedDynamicRange(val videoFormat: Int, val hdrModeEnabled: Boolean?) {
    companion object {
        /** From a decoder sample; null when it names no format. */
        fun of(sample: com.papi.nova.binding.video.PerfOverlaySample?): NovaDecodedDynamicRange? =
            sample?.videoFormat?.takeIf { it != 0 }?.let { NovaDecodedDynamicRange(it, sample.hdrModeEnabled) }
    }
}

/**
 * The HUD's quality chips, beside the codec it already shows.
 *
 * A chip is made only from a fact that is current, about this device's own stream, and
 * true. Anything unknown, stale or about another session makes no chip, so an older host
 * that does not report a fact simply shows none.
 */
object NovaHudQualityChips {
    /**
     * @param status the host status the HUD holds as current: answered within its freshness
     *   window, for an active stream. Null otherwise.
     * @param displayModeHz the refresh rate of the mode the streaming display is in now, read
     *   on this device while video is arriving. Null otherwise.
     */
    fun from(
        status: PolarisSessionStatus?,
        displayModeHz: Float? = null,
        presentation: PresentationTruth? = null,
        decoded: NovaDecodedDynamicRange? = null,
    ): List<NovaHudQualityChip> =
        listOfNotNull(dynamicRange(status, decoded), displayChip(displayModeHz)) + presentationChips(presentation)

    /**
     * What ran, HDR10 or SDR, and its bit depth (#519), so the prediction Play Setup showed before
     * launch can be checked against the launch.
     *
     * The bit depth is measured here: the format this device's decoder negotiated, 10-bit when it is
     * a Main10 or PyroWave 10-bit format. HDR10 is the host's own record of the stream it encodes
     * when the host gives one for this device's stream, else the stream's HDR signal to this decoder,
     * and never with an 8-bit format, which cannot carry it. A host record that contradicts itself
     * (HDR10 beside a downgrade) is not used. With neither a decoder format nor a usable host record
     * there is no chip: an unknown is not said as SDR.
     *
     * @param hostMustOwn the host record counts only for a stream this device owns, as the HUD
     *   holds it. The Command Center passes false: it already holds the record for its own session.
     */
    fun dynamicRange(
        status: PolarisSessionStatus?,
        decoded: NovaDecodedDynamicRange?,
        hostMustOwn: Boolean = true,
    ): NovaHudQualityChip? {
        val measuredBits = decoded?.videoFormat?.takeIf { it != 0 }?.let {
            if (it and MoonBridge.VIDEO_FORMAT_MASK_10BIT != 0) 10 else 8
        }
        val host = hostEffectiveMode(status, hostMustOwn)
        val bits = measuredBits ?: when (host) {
            "hdr10", "sdr_10bit" -> 10
            "sdr_8bit" -> 8
            else -> return null
        }
        val hdr = bits == 10 && when {
            host != null -> host == "hdr10"
            decoded == null -> false
            decoded.videoFormat and PYROWAVE_10BIT != 0 -> true
            else -> decoded.hdrModeEnabled == true
        }
        return when {
            hdr -> NovaHudQualityChip("HDR10 · 10-bit", "Stream: HDR10, 10-bit")
            bits == 10 -> NovaHudQualityChip("SDR · 10-bit", "Stream: SDR, 10-bit")
            else -> NovaHudQualityChip("SDR · 8-bit", "Stream: SDR, 8-bit")
        }
    }

    // Host frame timing (#242), from the shared reducer, only while video is arriving. Source-paced
    // is this device's own scheduling; it is never called VRR. Variable refresh is requested only
    // when this device asked, and active only with every piece of evidence at once. A fallback is
    // shown only to a player who turned the setting on explicitly; an automatic one stays in the
    // Command Center.
    private fun presentationChips(truth: PresentationTruth?): List<NovaHudQualityChip> {
        if (truth == null) return emptyList()
        return listOfNotNull(
            NovaHudQualityChip("Source-paced", "Frames shown on the host's timing").takeIf { truth.sourcePaced },
            truth.targetDelayMs?.takeIf { truth.sourcePaced }?.let {
                val ms = it.roundToInt()
                NovaHudQualityChip("Delay $ms ms", "Frames shown $ms milliseconds after their mapped host time")
            },
            NovaHudQualityChip("VRR requested", "Variable refresh requested").takeIf { truth.vrrRequested },
            NovaHudQualityChip("VRR active", "Variable refresh active").takeIf { truth.vrrActive },
            truth.fallback?.takeIf { truth.prominent && !truth.sourcePaced }?.let {
                val words = PresentationTruth.plain(it)
                NovaHudQualityChip("Source pacing: $words", "Host frame timing not in use: $words")
            },
        )
    }

    // Polaris's effective mode for the stream it encodes is hdr10, sdr_10bit or sdr_8bit.
    // Only hdr10 is HDR, and it describes the host's stream, not this panel. A downgrade
    // reported beside hdr10 contradicts it, and a contradiction is no record at all.
    private fun hostEffectiveMode(status: PolarisSessionStatus?, mustOwn: Boolean): String? {
        if (status == null) return null
        // The host describes the stream it serves its owner. A session this device only
        // watches, or one the host does not say is this device's, is not the stream here.
        if (mustOwn && (!status.authorityContractValid || !status.ownedByClient ||
                !status.clientRole.equals("owner", ignoreCase = true) || status.isShuttingDown)) {
            return null
        }
        val mode = status.health.hdrEffectiveMode.trim().lowercase(java.util.Locale.US)
        return when {
            mode == "hdr10" && status.isHdrDowngraded -> null
            mode in setOf("hdr10", "sdr_10bit", "sdr_8bit") -> mode
            else -> null
        }
    }

    private const val PYROWAVE_10BIT =
        MoonBridge.VIDEO_FORMAT_PYROWAVE_10BIT or MoonBridge.VIDEO_FORMAT_PYROWAVE_444_10BIT

    // The mode the display is set to, not frames shown, VRR or measured scanout, and the chip
    // says so: a bare "120 Hz" reads as the stream's own rate. The host's copy of the client
    // presentation report is never used: Polaris keeps it per device across sessions, so the
    // first status of a stream can carry the last stream's rate.
    private fun displayChip(displayModeHz: Float?): NovaHudQualityChip? {
        val hz = displayModeHz?.takeIf { it.isFinite() && it > 0f }?.roundToInt()?.takeIf { it > 0 } ?: return null
        return NovaHudQualityChip("Display mode $hz Hz", "Display mode: $hz hertz")
    }
}
