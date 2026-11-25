package com.papi.nova.ui

import com.papi.nova.api.PolarisHdrReadiness
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Play Setup says what the host expects of HDR before launch (#519): expected, not available and
 * why, checked at launch, or unknown from a host that predates the prediction (Polaris #776).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaPlaySetupHdrExpectationTest {
    private val text get() = testLaunchProfileText()

    private fun launch(expectation: String?, hdr: Boolean = true): JSONObject = JSONObject(
        """{"source":"deterministic_preset_v1","resolved_profile":{"policy_version":1,"preset":"auto","fields":{
            "display_mode":{"value":"1920x1080x120"},"display_width":{"value":1920},"display_height":{"value":1080},
            "target_fps":{"value":120},"target_bitrate_kbps":{"value":50000},"hdr":{"value":$hdr}}}}""",
    ).also { json -> expectation?.let { json.put("hdr_expectation", JSONObject(it)) } }

    private fun summary(expectation: String?, asked: Boolean? = true, hdr: Boolean = true) =
        buildTestLaunchProfileSummary(launch(expectation, hdr), clientAskedHdr = asked)!!

    @Test
    fun expectedSaysHdrOnThePlanAndExpectedOnItsPage() {
        val summary = summary("""{"state":"expected"}""")
        assertEquals("Resolved: 1920×1080 @ 120 FPS · 50 Mbps · HDR", summary.selectedLine)
        assertEquals(PolarisHdrReadiness.Expected, summary.hdrReadiness)
        assertEquals("Expected", summary.hdrLine!!.value)
        assertEquals(NovaHdrReadinessTone.GOOD, summary.hdrLine!!.tone)
        assertTrue(summary.hdrLine!!.detail.contains("HUD shows what ran"))
    }

    @Test
    fun checkedAtLaunchIsSaidAsItIsAndIsNoWarning() {
        val summary = summary("""{"state":"checked_at_launch"}""")
        assertEquals("Resolved: 1920×1080 @ 120 FPS · 50 Mbps · HDR checked at launch", summary.selectedLine)
        assertEquals("Checked at launch", summary.hdrLine!!.value)
        assertEquals(NovaHdrReadinessTone.PLAIN, summary.hdrLine!!.tone)
    }

    @Test
    fun unavailableSaysSdrAndNamesTheReasonInNovasWords() {
        // The host resolved hdr true, which the plan used to print as HDR for a Private Stream.
        val summary = summary(
            """{"state":"unavailable","reason_code":"headless_hdr_unavailable","message":"Host words."}""",
        )
        assertEquals("Resolved: 1920×1080 @ 120 FPS · 50 Mbps · SDR (HDR unavailable)", summary.selectedLine)
        assertEquals("Not available", summary.hdrLine!!.value)
        assertEquals(NovaHdrReadinessTone.WARN, summary.hdrLine!!.tone)
        assertEquals("Private Stream captures a host screen that reports no HDR.", summary.hdrLine!!.detail)
    }

    @Test
    fun aReasonNovaDoesNotKnowIsSaidInTheHostsOwnSentence() {
        val unknownCode = summary("""{"state":"unavailable","reason_code":"future_reason","message":"The new thing is off."}""")
        assertEquals("The new thing is off.", unknownCode.hdrLine!!.detail)
        val silent = summary("""{"state":"unavailable","reason_code":"future_reason"}""")
        assertEquals("The host does not expect HDR for this launch.", silent.hdrLine!!.detail)
    }

    @Test
    fun everyReasonCodeTheHostSendsHasNovasOwnSentence() {
        val codes = listOf(
            "worker_media_contract", "mode_unavailable", "hdr_not_requested", "client_profile_hdr_disabled",
            "paired_device_hdr_unsupported", "codec_hdr_unsupported", "headless_hdr_unavailable",
            "desktop_hdr_requires_kms", "kms_permission_missing", "display_not_hdr", "hdr_metadata_missing",
            "encoder_offers_no_hdr", "gamescope_build_not_hdr",
        )
        val sentences = codes.map { novaHdrReasonText(text, it, "HOST") }
        assertTrue(sentences.toString(), sentences.none { it == "HOST" || it.isBlank() })
        assertEquals(codes.size, sentences.distinct().size)
    }

    @Test
    fun everyReasonCodeInTheVendoredContractIsCovered() {
        // A code Polaris adds is vendored before it is shown in Nova's words (#813 added
        // gamescope_build_not_hdr); the list above has to grow with the contract.
        val schema = JSONObject(java.io.File("../shared/polaris/contract/polaris-v1-contract.json").readText())
        val codes = schema.getJSONObject("objects").getJSONObject("hdr_expectation").getJSONObject("enums")
            .getJSONArray("reason_code").let { array -> (0 until array.length()).map { array.getString(it) } }
        assertEquals(13, codes.size)
        for (code in codes) {
            assertTrue(code, novaHdrReasonText(text, code, "HOST") != "HOST")
        }
        assertEquals(
            "This host's gamescope can't send HDR, so this mode streams SDR.",
            novaHdrReasonText(text, "gamescope_build_not_hdr", "x"),
        )
    }

    @Test
    fun hdrNotRequestedIsNotAWarning() {
        val hostSays = summary("""{"state":"unavailable","reason_code":"hdr_not_requested","message":"x"}""", asked = null, hdr = false)
        assertEquals("Resolved: 1920×1080 @ 120 FPS · 50 Mbps · SDR (HDR not requested)", hostSays.selectedLine)
        assertEquals("Not requested", hostSays.hdrLine!!.value)
        assertEquals(NovaHdrReadinessTone.PLAIN, hostSays.hdrLine!!.tone)
        // This device not asking outranks whatever an older host would have said.
        val olderHost = summary(null, asked = false, hdr = false)
        assertEquals("Not requested", olderHost.hdrLine!!.value)
    }

    @Test
    fun anOlderHostIsUnknownAndThePlanKeepsWhatTheHostResolved() {
        val summary = summary(null)
        assertEquals(PolarisHdrReadiness.Unknown, summary.hdrReadiness)
        // As before #519: the host's resolved hdr, which is what it will ask for.
        assertEquals("Resolved: 1920×1080 @ 120 FPS · 50 Mbps · HDR", summary.selectedLine)
        assertEquals("Unknown", summary.hdrLine!!.value)
        assertEquals(NovaHdrReadinessTone.PLAIN, summary.hdrLine!!.tone)
        assertEquals("This host does not say before launch whether HDR will work. The HUD shows what ran.", summary.hdrLine!!.detail)
        assertNull(novaHdrPlanPart(text, PolarisHdrReadiness.Unknown, clientAskedHdr = true))
    }

    @Test
    fun aSpaceLaunchSaysItsMediaContract() {
        val space = JSONObject(
            """{"source":"worker_profile_v1","resolved_profile":{"policy_version":1,"fields":{
                "target_fps":{"value":60},"hdr":{"value":false}}},
                "hdr_expectation":{"state":"unavailable","reason_code":"worker_media_contract","message":"x"}}""",
        )
        val summary = buildTestLaunchProfileSummary(space, clientAskedHdr = true, spaceName = "Couch")!!
        assertEquals("Spaces stream H.264 in SDR.", summary.hdrLine!!.detail)
        assertTrue(summary.selectedLine, summary.selectedLine.endsWith("SDR (HDR unavailable)"))
    }

    @Test
    fun thePlansPageCarriesTheHdrFactAfterWhatWasAsked() {
        val summary = summary("""{"state":"unavailable","reason_code":"display_not_hdr","message":"x"}""")
        val plan = novaPlaySetupPlan(
            modeLabel = "Mirror Desktop",
            lines = listOf(novaPlaySetupValue(summary.selectedLine)),
            summary = summary,
            lastSessionKey = "Last Session",
            limitedByKey = "Limited By",
            askedKey = "Asked / Granted",
            profileKey = "Profile",
            grantedFormat = "Granted: %s",
            hostFacts = listOf(NovaPlaySetupFact(key = "Host Default", value = "Private Stream")),
            hdrKey = "HDR",
        )
        val keys = plan.facts.map { it.key }
        assertEquals(keys.indexOf("Host Default") - 1, keys.indexOf("HDR"))
        val hdr = plan.facts.single { it.key == "HDR" }
        assertEquals("Not available", hdr.value)
        assertEquals("The host display this mode captures is not in HDR.", hdr.detail)
        assertEquals(NovaPlaySetupTone.WARN, hdr.tone)
        // A caller with no key for it, as Every Game's plan, shows none.
        val withoutKey = novaPlaySetupPlan("Mirror Desktop", emptyList(), summary, "a", "b", "c", "d", "%s")
        assertTrue(withoutKey.facts.none { it.value == "Not available" })
    }

    @Test
    fun aModeSaysItsHintOnWhereItRuns() {
        assertEquals("HDR expected in this mode.", novaModeHdrLine(text, PolarisHdrReadiness.Expected))
        assertEquals("HDR is checked at launch in this mode.", novaModeHdrLine(text, PolarisHdrReadiness.CheckedAtLaunch))
        assertEquals(
            "No HDR in this mode. Mirror Desktop needs KMS capture, and Polaris started without the permission it needs.",
            novaModeHdrLine(text, PolarisHdrReadiness.Unavailable("kms_permission_missing", "x")),
        )
        assertEquals("", novaModeHdrLine(text, PolarisHdrReadiness.Unknown))
        val picker = buildGameModePickerState(
            modes = listOf(
                mode("headless_stream", PolarisHdrReadiness.Unavailable("headless_hdr_unavailable", "")),
                mode("desktop_display", PolarisHdrReadiness.Expected),
                mode("host_virtual_display", PolarisHdrReadiness.Unknown),
            ),
            allowedModes = emptyList(),
            playMode = "headless_stream",
            hasExplicitOverride = false,
            title = "Where It Runs",
            hostDefaultLabel = "Host default",
            hdrLine = { novaModeHdrLine(text, it) },
        )
        assertEquals(
            listOf(
                "No HDR in this mode. Private Stream captures a host screen that reports no HDR.",
                "HDR expected in this mode.",
                "",
            ),
            picker.choices.map { it.hdrLine },
        )
    }

    @Test
    @Config(qualifiers = "de")
    fun aGermanDeviceReadsThePredictionInGerman() {
        val summary = summary("""{"state":"checked_at_launch"}""")
        assertTrue(summary.selectedLine, summary.selectedLine.endsWith("HDR wird beim Start geprüft"))
        assertEquals("Beim Start geprüft", summary.hdrLine!!.value)
        assertEquals("Unbekannt", summary(null).hdrLine!!.value)
    }

    private fun mode(id: String, hint: PolarisHdrReadiness) = NovaPolarisModeUiState(
        mode = id,
        label = id,
        selected = false,
        selectedDesired = false,
        selectedEffective = false,
        enabled = true,
        available = true,
        reason = "",
        restartRequired = false,
        statusLabel = "",
        hdrHint = hint,
    )
}
