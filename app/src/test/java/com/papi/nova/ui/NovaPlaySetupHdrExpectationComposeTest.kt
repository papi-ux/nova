package com.papi.nova.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.papi.nova.ui.compose.NovaComposeTheme
import com.papi.nova.ui.panel.NovaPageStackHost
import com.papi.nova.ui.panel.NovaPanelState
import com.papi.nova.ui.panel.NovaTestKeys
import com.papi.nova.ui.panel.setPanelContent
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Before launch Play Setup shows the host's HDR prediction (#519): in the plan card's line, and as
 * a fact the cursor reaches on the plan's page, for every state including an older host. After
 * launch the HUD's chip says what ran and its bit depth.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp")
class NovaPlaySetupHdrExpectationComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private enum class State(val expectation: String?, val asked: Boolean, val part: String, val value: String, val detail: String) {
        EXPECTED("""{"state":"expected"}""", true, "HDR", "Expected", "The host expects this launch to stream HDR10."),
        UNAVAILABLE(
            """{"state":"unavailable","reason_code":"headless_hdr_unavailable","message":"x"}""", true,
            "SDR (HDR unavailable)", "Not available", "Private Stream captures a host screen that reports no HDR.",
        ),
        CHECKED_AT_LAUNCH("""{"state":"checked_at_launch"}""", true, "HDR checked at launch", "Checked at launch",
            "The host can tell only once the stream starts."),
        OLDER_HOST(null, true, "HDR", "Unknown", "This host does not say before launch whether HDR will work."),
        NOT_REQUESTED("""{"state":"unavailable","reason_code":"hdr_not_requested","message":"x"}""", false,
            "SDR (HDR not requested)", "Not requested", "HDR is off in this client's Settings"),
    }

    private fun plan(state: State): NovaPlaySetupPlan {
        val launch = JSONObject(
            """{"source":"deterministic_preset_v1","resolved_profile":{"policy_version":1,"preset":"auto","fields":{
                "display_mode":{"value":"1920x1080x120"},"display_width":{"value":1920},"display_height":{"value":1080},
                "target_fps":{"value":120},"target_bitrate_kbps":{"value":50000},"hdr":{"value":${state.asked}}}}}""",
        )
        state.expectation?.let { launch.put("hdr_expectation", JSONObject(it)) }
        val summary = buildTestLaunchProfileSummary(launch, clientAskedHdr = state.asked)!!
        return novaPlaySetupPlan(
            modeLabel = "Private Stream",
            lines = listOf(novaPlaySetupValue(summary.selectedLine)),
            summary = summary,
            lastSessionKey = "Last Session",
            limitedByKey = "Limited By",
            askedKey = "Asked / Granted",
            profileKey = "Profile",
            grantedFormat = "Granted: %s",
            hdrKey = "HDR",
        )
    }

    @Test
    fun theCardsLineSaysThePredictionForEveryState() {
        var state by mutableStateOf(State.EXPECTED)
        rule.setPanelContent {
            Box(Modifier.width(476.dp)) {
                val shown = plan(state)
                NovaPlaySetupPlanCard(title = "What Will Happen", value = shown.mode, line = novaPlaySetupPlanSummary(shown).orEmpty())
            }
        }
        for (each in State.entries) {
            state = each
            rule.onNodeWithText("1920×1080 @ 120 FPS · 50 Mbps · ${each.part}", useUnmergedTree = true).assertIsDisplayed()
        }
    }

    @Test fun thePlansPageSaysExpected() = walkThePlansPageTo(State.EXPECTED)
    @Test fun thePlansPageSaysNotAvailableAndWhy() = walkThePlansPageTo(State.UNAVAILABLE)
    @Test fun thePlansPageSaysCheckedAtLaunch() = walkThePlansPageTo(State.CHECKED_AT_LAUNCH)
    @Test fun thePlansPageSaysUnknownForAnOlderHost() = walkThePlansPageTo(State.OLDER_HOST)
    @Test fun thePlansPageSaysNotRequested() = walkThePlansPageTo(State.NOT_REQUESTED)

    /** The HDR fact is on the plan's page after what was asked, and the cursor reaches it. */
    private fun walkThePlansPageTo(state: State) {
        val panel = NovaPanelState()
        panel.open(PlaySetupPage.Plan("What Will Happen", plan(state)))
        val keys = rule.setPanelContent {
            NovaPageStackHost(state = panel) { page -> if (page is PlaySetupPage.Plan) NovaPlaySetupPlanPage(page) }
        }
        rule.onNodeWithText(state.value, useUnmergedTree = true).assertExists()
        // Statement, Profile, Asked / Granted, then HDR: its reason is read whole with focus on it.
        repeat(3) { keys.press(NovaTestKeys.DOWN) }
        rule.onNodeWithText(state.detail, substring = true).assertIsFocused()
        rule.onNodeWithText(state.detail, substring = true).assertIsDisplayed()
    }

    @Test
    fun theHudSaysWhatRanAndItsBitDepth() {
        val main10 = NovaDecodedDynamicRange(0x0200, hdrModeEnabled = true)
        val cases = listOf(
            NovaDecodedDynamicRange(0x0200, true) to "Stream: HDR10, 10-bit",
            main10.copy(hdrModeEnabled = false) to "Stream: SDR, 10-bit",
            NovaDecodedDynamicRange(0x0100, false) to "Stream: SDR, 8-bit",
        )
        var decoded by mutableStateOf(cases.first().first)
        var mode by mutableStateOf(NovaHudMode.PERFORMANCE)
        rule.setContent {
            NovaComposeTheme {
                NovaStreamHudContent(
                    NovaHudUiState.preview(mode).copy(qualityChips = NovaHudQualityChips.from(null, decoded = decoded)),
                )
            }
        }
        for ((reading, description) in cases) {
            decoded = reading
            for (shown in listOf(NovaHudMode.PERFORMANCE, NovaHudMode.DEBUG)) {
                mode = shown
                rule.onNodeWithContentDescription(description).assertIsDisplayed()
            }
        }
    }
}
