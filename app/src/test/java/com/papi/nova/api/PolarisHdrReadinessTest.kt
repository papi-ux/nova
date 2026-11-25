package com.papi.nova.api

import com.papi.nova.preferences.PreferenceConfiguration.FormatOption
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The host's HDR prediction (Polaris #776, docs/hdr-readiness.md) as Nova reads it (#519): three
 * states, a reason and the host's sentence with unavailable, and unknown for anything else,
 * including an older host that sends neither field.
 */
@Config(sdk = [33])
@RunWith(RobolectricTestRunner::class)
class PolarisHdrReadinessTest {
    @Test
    fun eachStateTheHostSendsIsReadAsItself() {
        assertEquals(PolarisHdrReadiness.Expected, parseHdrReadiness(JSONObject("""{"state":"expected"}""")))
        assertEquals(PolarisHdrReadiness.CheckedAtLaunch, parseHdrReadiness(JSONObject("""{"state":"checked_at_launch"}""")))
        assertEquals(
            PolarisHdrReadiness.Unavailable("headless_hdr_unavailable", "Private Stream captures labwc, which reports no HDR."),
            parseHdrReadiness(JSONObject(
                """{"state":"unavailable","reason_code":"headless_hdr_unavailable","message":"Private Stream captures labwc, which reports no HDR."}""",
            )),
        )
    }

    @Test
    fun anOlderHostOrAnUnfamiliarAnswerIsUnknown() {
        assertEquals(PolarisHdrReadiness.Unknown, parseHdrReadiness(null))
        for (raw in listOf("""{}""", """{"state":"maybe"}""", """{"state":"EXPECTED"}""", """{"state":1}""", """{"state":null}""")) {
            assertEquals(raw, PolarisHdrReadiness.Unknown, parseHdrReadiness(JSONObject(raw)))
        }
        // The /optimize answer of a host that predates #776 has no hdr_expectation at all.
        assertEquals(PolarisHdrReadiness.Unknown, launchHdrExpectation(JSONObject("""{"source":"deterministic_preset_v1","hdr":true}""")))
        assertEquals(PolarisHdrReadiness.Unknown, launchHdrExpectation(null))
        // A field of the wrong type is no answer either.
        assertEquals(PolarisHdrReadiness.Unknown, launchHdrExpectation(JSONObject("""{"hdr_expectation":"expected"}""")))
    }

    @Test
    fun theHostsSentenceIsKeptOnOneLineAndBounded() {
        val readiness = parseHdrReadiness(JSONObject().put("state", "unavailable").put("reason_code", "  new_reason ")
            .put("message", "First line.\nSecond\tline. " + "x".repeat(400)))
        readiness as PolarisHdrReadiness.Unavailable
        assertEquals("new_reason", readiness.reasonCode)
        assertTrue(readiness.message.startsWith("First line. Second line. "))
        assertFalse(readiness.message.contains('\n'))
        assertEquals(320, readiness.message.length)
        // An unavailable answer without its code or sentence is still unavailable, with both blank.
        assertEquals(PolarisHdrReadiness.Unavailable("", ""), parseHdrReadiness(JSONObject("""{"state":"unavailable"}""")))
    }

    @Test
    fun theOptimizeAnswerAndEachModeRowCarryTheirOwnPrediction() {
        assertEquals(
            PolarisHdrReadiness.CheckedAtLaunch,
            launchHdrExpectation(JSONObject("""{"hdr_expectation":{"state":"checked_at_launch"}}""")),
        )
        val settings = PolarisApiClient.parseClientSettingsResponse(JSONObject(
            """{"version":1,"desired":{},"effective":{},"capabilities":{"modes":[
                {"value":"headless_stream","label":"Private Stream","available":true,
                 "hdr_hint":{"state":"unavailable","reason_code":"headless_hdr_unavailable","message":"No HDR."}},
                {"value":"desktop_display","label":"Mirror Desktop","available":true,"hdr_hint":{"state":"expected"}},
                {"value":"gamescope_stream","label":"Gamescope Stream","available":true,
                 "hdr_hint":{"state":"checked_at_launch","gamescope_source":"packaged","gamescope_stamp":"+polhdr2"}},
                {"value":"host_virtual_display","label":"Host Virtual Display","available":true}]}}""",
        ))
        assertEquals(
            listOf(
                PolarisHdrReadiness.Unavailable("headless_hdr_unavailable", "No HDR."),
                PolarisHdrReadiness.Expected,
                PolarisHdrReadiness.CheckedAtLaunch,
                // A row from a host that predates hdr_hint.
                PolarisHdrReadiness.Unknown,
            ),
            settings.capabilities.modes.map { it.hdrHint },
        )
    }

    @Test
    fun theOptimizeQuestionNamesTheCodecOnlyWhenThisLaunchHasOne() {
        assertEquals("hevc", hdrQueryCodec(FormatOption.FORCE_HEVC))
        assertEquals("av1", hdrQueryCodec(FormatOption.FORCE_AV1))
        assertEquals("h264", hdrQueryCodec(FormatOption.FORCE_H264))
        assertEquals("pyrowave", hdrQueryCodec(FormatOption.FORCE_PYROWAVE))
        // Auto is negotiated at launch, so the host is asked about no codec.
        assertEquals("", hdrQueryCodec(FormatOption.AUTO))
        assertEquals("", hdrQueryCodec(null))

        fun path(codec: String) = PolarisApiClient.buildOptimizationPath("fixture", "fixture-game", hdr = true, codec = codec)
        assertTrue(path("hevc").endsWith("&hdr=1&codec=hevc"))
        assertTrue(path(" AV1 ").endsWith("&hdr=1&codec=av1"))
        for (none in listOf("", "auto", "vp9", "hevc&x=1")) {
            assertFalse(none, path(none).contains("codec="))
        }
    }
}
