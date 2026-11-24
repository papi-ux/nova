package com.papi.nova.ui

import android.content.Context
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.papi.nova.network.NetworkLaunchProfileChoice
import com.papi.nova.network.NetworkProfileRule
import com.papi.nova.network.NetworkRuleMatch
import com.papi.nova.profiles.ProfilesManager
import com.papi.nova.profiles.SettingsProfile
import com.papi.nova.preferences.*
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaSettingOriginsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var manager: ProfilesManager
    private fun profile(name: String, options: Map<String, Any>?) =
        SettingsProfile(UUID.randomUUID(), name, 1, 1, options).also { manager.add(it) }

    @Before fun prepare() {
        NovaTierRuntime.installForTest(null)
        ProfilesManager.instance = null
        manager = ProfilesManager.getInstance()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().putString("list_fps", "60").commit()
    }

    @After fun finish() { NovaTierRuntime.installForTest(null); ProfilesManager.instance = null }

    @Test fun generatedPictureValuesNameThePresetAndItsActualSelectingLayer() {
        NovaTierRuntime.installForTest(NovaTierInputs(NovaSize(1920,1080), listOf(60,120), NovaDistance.HAND,
            NovaDeviceCapabilities(listOf(NovaCodecCapability(NovaCodecChoice.HEVC, "fixture", listOf(
                NovaDecodePoint(NovaSize(1280,720),120), NovaDecodePoint(NovaSize(1920,1080),120),
                NovaDecodePoint(NovaSize(3840,2160),60)))))))
        val home = profile("Home", mapOf(NovaSettingsMigration.TIER to "recommended", "list_fps" to "30"))
        manager.setActive(home.getUuid())
        val prefs = manager.getOverlayingSharedPreferences(context)
        assertTrue(NovaStreamSettings.generatedPlan(prefs)!!.available)
        val facts = NovaSettingOrigins.facts(context, null, listOf(
            NovaSettingOrigins.Field("FPS", "list_fps", "120 FPS"),
            NovaSettingOrigins.Field("HDR", "checkbox_enable_hdr", "SDR"),
            NovaSettingOrigins.Field("Bitrate", "seekbar_bitrate_kbps", "5000 kbps", meteredDefault = true),
            NovaSettingOrigins.Field("Codec", "video_format", "HEVC", gameOverride = true),
            NovaSettingOrigins.Field("Metered", "seekbar_metered_bitrate_kbps", "9000 kbps")), null)
        assertTrue(facts[0].detail.contains("Recommended picture preset"))
        assertTrue(facts[0].detail.contains("Home"))
        assertFalse(facts[1].detail.contains("picture preset"))
        assertTrue(facts[2].detail.contains("one quarter"))
        assertTrue(facts[2].detail.contains("Recommended picture preset"))
        assertTrue(facts[3].detail.contains("this game"))
        assertFalse(facts[3].detail.contains("picture preset"))
        assertFalse(facts[4].detail.contains("picture preset"))
    }

    @Test fun theSourceUsesTheSameOverlayIncludingMissingAndNullProfileFallbacks() {
        val active = profile("Home", mapOf("list_fps" to "90"))
        val named = profile("Travel", mapOf("video_format" to "forceh265"))
        val empty = profile("No options", null)
        manager.setActive(active.getUuid())
        assertEquals("60", manager.getOverlayingSharedPreferences(context, named.getUuid().toString()).getString("list_fps", null))
        assertNull(manager.profileSupplyingPreference(named.getUuid().toString(), "list_fps"))
        for (id in listOf(null, "malformed", empty.getUuid().toString())) {
            assertEquals("90", manager.getOverlayingSharedPreferences(context, id).getString("list_fps", null))
            assertSame(active, manager.profileSupplyingPreference(id, "list_fps"))
        }
        assertSame(active, manager.getActive())
    }

    @Test fun equalValuesStillIdentifyTheProfileThatSuppliedThem() {
        val active = profile("Home", mapOf("list_fps" to "60"))
        manager.setActive(active.getUuid())
        assertSame(active, manager.profileSupplyingPreference(null, "list_fps"))
        val facts = NovaSettingOrigins.facts(context, null,
            listOf(NovaSettingOrigins.Field("FPS", "list_fps", "60 FPS")), null)
        assertTrue(facts.single().detail.contains("Home"))
        assertTrue(facts.single().detail.contains("not confirmed"))
    }

    @Test fun gameChoicesOutrankSavedSourceLabelsWithoutChangingAnyPreferences() {
        val active = profile("Home", mapOf("list_fps" to "90"))
        manager.setActive(active.getUuid())
        val before = manager.getOverlayingSharedPreferences(context).all.toMap()
        val facts = NovaSettingOrigins.facts(context, null,
            listOf(NovaSettingOrigins.Field("FPS", "list_fps", "120 FPS", gameOverride = true)), null)
        assertTrue(facts.single().detail.contains("this game"))
        assertEquals(before, manager.getOverlayingSharedPreferences(context).all)
        val confirmed = NovaSettingOrigins.facts(context, null,
            listOf(NovaSettingOrigins.Field("FPS", "list_fps", "120 FPS", gameOverride = true,
                resolvedKey = "target_fps", hostValue = "60 FPS")), trusted()).single()
        assertTrue(confirmed.detail.contains("Earlier host check"))
        assertTrue(confirmed.detail.contains("replaces it at launch"))
    }

    @Test fun ruleNamesOnlyTheProfileThatActuallySuppliesAField() {
        val active = profile("Home", mapOf("list_fps" to "90"))
        val named = profile("Travel", mapOf("list_fps" to "60"))
        val empty = profile("Empty", null)
        manager.setActive(active.getUuid())
        fun fact(selected: SettingsProfile): NovaPlaySetupFact {
            val uuid = selected.getUuid().toString()
            val choice = NetworkLaunchProfileChoice(uuid, NetworkLaunchProfileChoice.Source.RULE,
                NetworkRuleMatch(1, NetworkProfileRule(uuid)))
            return NovaSettingOrigins.facts(context, choice,
                listOf(NovaSettingOrigins.Field("FPS", "list_fps", "60 FPS")), null).single()
        }
        assertTrue(fact(named).detail.contains("Travel, selected by rule 2"))
        assertTrue(fact(empty).detail.contains("Settings Profile: Home"))
        assertFalse(fact(empty).detail.contains("selected by rule"))
    }

    @Test fun partialOrUntrustedHostAnswersCannotBeRelabelledAsChosenValues() {
        val field = NovaSettingOrigins.Field("FPS", "list_fps", "60 FPS", resolvedKey = "target_fps", hostValue = "120 FPS")
        for (host in listOf(null, JSONObject(), trusted().put("source", "polaris_cached"),
                trusted().apply { getJSONObject("resolved_profile").getJSONObject("fields").remove("hdr") })) {
            val fact = NovaSettingOrigins.facts(context, null, listOf(field), host).single()
            assertFalse(fact.detail.contains("120 FPS"))
            assertTrue(fact.detail.contains("not confirmed"))
        }
    }

    @Test fun aValidatedHostFieldShowsItsValueAndRealLockOrNormalization() {
        val field = NovaSettingOrigins.Field("FPS", "list_fps", "120 FPS", resolvedKey = "target_fps", hostValue = "60 FPS")
        val host = trusted()
        assertTrue(NovaSettingOrigins.facts(context, null, listOf(field), host).single().detail.contains("locked"))
        host.getJSONObject("resolved_profile").getJSONObject("fields").getJSONObject("target_fps").put("normalized", true)
        val fact = NovaSettingOrigins.facts(context, null, listOf(field), host).single()
        assertTrue(fact.detail.contains("60 FPS"))
        assertTrue(fact.detail.contains("adjusted"))
    }

    @Test fun hostAnswerKeepsTheOriginalReplySeparateFromLocalChoicesAndRetiresOldProfiles() {
        val raw = trusted()
        val state = NovaGameDetailOptimizationState(rawOptimization = raw)
        val choice = NetworkLaunchProfileChoice("home", NetworkLaunchProfileChoice.Source.OVERRIDE,
            profileRevision = mapOf("list_fps" to "60"))
        assertSame(raw, NovaSettingOrigins.hostAnswer(state, choice, choice))
        val composed = NovaLaunchStreamOverride.compose(raw, null, 120, 1920, 1080, 60)!!
        assertEquals(120.0, composed.getJSONObject("resolved_profile").getJSONObject("fields")
            .getJSONObject("target_fps").getDouble("value"), 0.0)
        assertEquals(60, NovaSettingOrigins.hostAnswer(state, choice, choice)!!
            .getJSONObject("resolved_profile").getJSONObject("fields").getJSONObject("target_fps").getInt("value"))
        assertNull(NovaSettingOrigins.hostAnswer(state.copy(preflightInFlight = true), choice, choice))
        assertNull(NovaSettingOrigins.hostAnswer(state.copy(preflightFailed = true), choice, choice))
        assertNull(NovaSettingOrigins.hostAnswer(state, choice.copy(profileUuid = "travel"), choice))
        assertNull(NovaSettingOrigins.hostAnswer(state, choice.copy(profileRevision = mapOf("list_fps" to "90")), choice))
    }

    private fun trusted(): JSONObject {
        val fields = JSONObject()
        for ((key, value) in mapOf("display_mode" to "1920x1080x60", "display_width" to 1920,
                "display_height" to 1080, "target_fps" to 60, "target_bitrate_kbps" to 20_000, "hdr" to false)) {
            fields.put(key, JSONObject().put("value", value).put("source", "explicit_launch_request")
                .put("reason_code", "requested_setting").put("locked", true).put("normalized", false))
        }
        return JSONObject().put("source", "deterministic_preset_v1").put("resolved_profile",
            JSONObject().put("policy_version", 1).put("fields", fields))
    }
}
