package com.papi.nova.ui

import com.papi.nova.api.PolarisSessionStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Config(sdk = [33])
@RunWith(RobolectricTestRunner::class)
class NovaHudQualityChipsTest {
    @Test
    fun theHostsRecordSaysHdrOrSdrAndItsBitDepth() {
        assertEquals(listOf("HDR10 · 10-bit"), labels(owned(hdr = "hdr10")))
        assertEquals(listOf("HDR10 · 10-bit"), labels(owned(hdr = " HDR10 ")))
        // What ran is said whichever it was (#519): ten-bit SDR is not HDR, and eight-bit is neither.
        assertEquals(listOf("SDR · 10-bit"), labels(owned(hdr = "sdr_10bit")))
        assertEquals(listOf("SDR · 8-bit"), labels(owned(hdr = "sdr_8bit")))
        // An older host that reports no mode, with no decoder reading, says nothing rather than SDR.
        assertEquals(emptyList<String>(), labels(owned(hdr = "")))
        assertEquals("Stream: SDR, 10-bit", NovaHudQualityChips.from(owned(hdr = "sdr_10bit")).single().description)
    }

    @Test
    fun theBitDepthIsMeasuredFromTheFormatThisDecoderRuns() {
        val main10 = NovaDecodedDynamicRange(MoonBridgeFormats.HEVC_MAIN10, hdrModeEnabled = true)
        // An older host: the decoder's own reading decides, HDR from the stream's HDR signal.
        assertEquals(listOf("HDR10 · 10-bit"), labels(owned(hdr = ""), decoded = main10))
        assertEquals(listOf("SDR · 10-bit"), labels(null, decoded = main10.copy(hdrModeEnabled = false)))
        assertEquals(listOf("SDR · 10-bit"), labels(null, decoded = NovaDecodedDynamicRange(MoonBridgeFormats.AV1_MAIN10, false)))
        assertEquals(listOf("SDR · 8-bit"), labels(null, decoded = NovaDecodedDynamicRange(MoonBridgeFormats.H264, true)))
        // An eight-bit format carries no HDR10, whatever the host's record says.
        assertEquals(listOf("SDR · 8-bit"), labels(owned(hdr = "hdr10"), decoded = NovaDecodedDynamicRange(MoonBridgeFormats.HEVC, true)))
        // The host's record decides HDR or SDR for a ten-bit stream: a downgrade is SDR.
        assertEquals(listOf("SDR · 10-bit"), labels(owned(hdr = "sdr_10bit"), decoded = main10))
        // PyroWave's ten-bit formats are its HDR10; it has no HDR signal of its own.
        assertEquals(listOf("HDR10 · 10-bit"), labels(null, decoded = NovaDecodedDynamicRange(MoonBridgeFormats.PYROWAVE_10BIT, null)))
        assertEquals(listOf("SDR · 8-bit"), labels(null, decoded = NovaDecodedDynamicRange(MoonBridgeFormats.PYROWAVE, null)))
        // A watcher's own decoder still says what it is decoding; the owner's record does not.
        val watching = owned(hdr = "hdr10").copy(clientRole = "viewer", ownedByClient = false)
        assertEquals(listOf("SDR · 10-bit"), labels(watching, decoded = main10.copy(hdrModeEnabled = false)))
    }

    @Test
    fun aDecoderSampleWithoutAFormatIsNoReading() {
        val sample = com.papi.nova.binding.video.PerfOverlaySample(60.0, 60.0, 60.0, 1920, 1080, "HEVC", 2, 1, 3.0, 0.0)
        assertEquals(null, NovaDecodedDynamicRange.of(sample))
        assertEquals(null, NovaDecodedDynamicRange.of(null))
        assertEquals(
            NovaDecodedDynamicRange(MoonBridgeFormats.HEVC_MAIN10, true),
            NovaDecodedDynamicRange.of(sample.copy(videoFormat = MoonBridgeFormats.HEVC_MAIN10, hdrModeEnabled = true)),
        )
    }

    @Test
    fun hdr10ForAStreamThisDeviceDoesNotOwnMakesNoChip() {
        val hdr = owned(hdr = "hdr10")
        for (other in listOf(
            hdr.copy(clientRole = "viewer", ownedByClient = false),
            hdr.copy(clientRole = "none", ownedByClient = false),
            hdr.copy(authorityContractValid = false),
            hdr.copy(shutdownRequested = true),
        )) {
            assertEquals(emptyList<String>(), labels(other))
        }
        assertEquals(emptyList<String>(), labels(null))
    }

    @Test
    fun hdr10BesideADowngradeReportMakesNoChip() {
        val contradicted = owned(hdr = "hdr10").let {
            it.copy(health = it.health.copy(primaryIssue = "hdr_downgraded"))
        }
        assertEquals(emptyList<String>(), labels(contradicted))
    }

    @Test
    fun aStaleHostEchoOfTheClientsRefreshRateCannotMakeTheHzChip() {
        // Polaris keeps each device's last presentation report across sessions, and calls
        // it synced. Even a synced echo is never the source of the chip.
        val echo = owned(hdr = "").copy(
            clientPresentation = PolarisSessionStatus.ClientPresentationStatus(
                status = "synced",
                appliedRefreshRateHz = 120.0,
                targetRefreshRateHz = 120.0
            )
        )
        assertEquals(emptyList<String>(), labels(echo, displayModeHz = null))
        assertEquals(listOf("Display mode 60 Hz"), labels(echo, displayModeHz = 60f))
    }

    @Test
    fun theDisplayChipIsTheModeRateAndOnlyAPositiveOne() {
        val chip = NovaHudQualityChips.from(null, displayModeHz = 119.88f).single()
        assertEquals("Display mode 120 Hz", chip.label)
        assertEquals("Display mode: 120 hertz", chip.description)
        for (unknown in listOf(0f, -60f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals(emptyList<String>(), labels(null, displayModeHz = unknown))
        }
    }

    @Test
    fun theHudStateDropsChipsWhoseReadingsHaveGoneStale() {
        val status = owned(hdr = "hdr10")
        assertEquals(listOf("HDR10 · 10-bit", "Display mode 120 Hz"), hud(status, hostFresh = true, mediaFresh = true).qualityChips.map { it.label })
        // A host answer older than the HUD's window no longer speaks for the stream.
        assertEquals(listOf("Display mode 120 Hz"), hud(status, hostFresh = false, mediaFresh = true).qualityChips.map { it.label })
        // A display rate beside video that stopped arriving describes nothing.
        assertEquals(listOf("HDR10 · 10-bit"), hud(status, hostFresh = true, mediaFresh = false).qualityChips.map { it.label })
        // The decoder's reading is a media fact: it goes when video stops arriving.
        val decoded = NovaDecodedDynamicRange(MoonBridgeFormats.HEVC_MAIN10, hdrModeEnabled = false)
        assertEquals(listOf("SDR · 10-bit", "Display mode 120 Hz"),
            hud(status, hostFresh = false, mediaFresh = true, decoded = decoded).qualityChips.map { it.label })
        assertEquals(emptyList<String>(),
            hud(status, hostFresh = false, mediaFresh = false, decoded = decoded).qualityChips.map { it.label })
        assertEquals(emptyList<String>(),
            hud(status.copy(streamingActive = false), hostFresh = true, mediaFresh = false).qualityChips.map { it.label })
    }

    private fun labels(status: PolarisSessionStatus?, displayModeHz: Float? = null, decoded: NovaDecodedDynamicRange? = null) =
        NovaHudQualityChips.from(status, displayModeHz, decoded = decoded).map { it.label }

    /** MoonBridge's format bits, spelled out so a renumbering there fails here. */
    private object MoonBridgeFormats {
        const val H264 = 0x0001
        const val HEVC = 0x0100
        const val HEVC_MAIN10 = 0x0200
        const val AV1_MAIN10 = 0x2000
        const val PYROWAVE = 0x10000
        const val PYROWAVE_10BIT = 0x40000
    }

    private fun hud(status: PolarisSessionStatus, hostFresh: Boolean, mediaFresh: Boolean,
                    decoded: NovaDecodedDynamicRange? = null) = NovaHudUiState.from(
        mode = NovaHudMode.PERFORMANCE,
        fps = 119.0,
        targetFps = 120.0,
        latencyMs = 12,
        codec = "hevc",
        bitrateKbps = 30000,
        width = 1920,
        height = 1080,
        status = status,
        sparklineSamples = listOf(119f),
        mediaFresh = mediaFresh,
        hostFresh = hostFresh,
        displayModeHz = 120f,
        decodedDynamicRange = decoded
    )

    private fun owned(hdr: String) = PolarisSessionStatus(
        state = "streaming",
        streamingActive = true,
        clientRole = "owner",
        ownedByClient = true,
        authorityContractValid = true,
        dynamicRange = if (hdr.trim().equals("hdr10", ignoreCase = true)) 1 else 0,
        health = PolarisSessionStatus.HealthStatus(grade = "good", hdrEffectiveMode = hdr)
    )
}
