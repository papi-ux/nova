package com.papi.nova.ui

import com.papi.nova.api.PolarisCapabilities
import com.papi.nova.nvstream.StreamConfiguration
import com.papi.nova.nvstream.jni.MoonBridge
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [com.papi.nova.shadows.ShadowMoonBridge::class])
class NovaPyroWaveLaunchTest {
    private fun plan(): JSONObject {
        val fields = JSONObject()
        for ((key, value) in mapOf("display_mode" to "1920x1080x60", "display_width" to 1920,
                "display_height" to 1080, "target_fps" to 60, "target_bitrate_kbps" to 20000, "hdr" to true)) {
            fields.put(key, JSONObject().put("value", value).put("source", "client_launch_request")
                .put("reason_code", "requested").put("locked", false).put("normalized", false))
        }
        return JSONObject().put("source", "deterministic_preset_v1")
            .put("resolved_profile", JSONObject().put("policy_version", 1).put("fields", fields))
            .put("topology_resolution", JSONObject().put("resolved", "headless_stream")
                .put("requested", "headless_stream").put("locked", true).put("source", "client_launch_request")
                .put("reason_code", "requested").put("normalized", false).put("mirror_desktop_requested", false)
                .put("force_private_after_steam_close_requested", false).put("app_uuid", "game").put("app_id", "12"))
    }

    @Test fun onlyThisLaunchesKnownCaptureFailureCanOfferSdr() {
        val hint = JSONObject().put("state", "unavailable").put("reason_code", "headless_hdr_unavailable")
        val opt = plan().put("hdr_hint", hint).put("hdr_route", JSONObject().put("hdr_expectation", hint))
        assertNull(NovaPyroWaveLaunch.sdrCapture(opt, "game", "headless_stream"))
        opt.put("hdr_expectation", hint)
        for (code in listOf("headless_hdr_unavailable", "gamescope_build_not_hdr", "display_not_hdr")) {
            hint.put("reason_code", code)
            assertEquals(code, NovaPyroWaveLaunch.sdrCapture(opt, "game", "headless_stream")?.reasonCode)
        }
        for (code in listOf("hdr_not_requested", "encoder_offers_no_hdr", "kms_permission_missing",
                "client_profile_hdr_disabled", "unknown_future_reason")) {
            hint.put("reason_code", code)
            assertNull(NovaPyroWaveLaunch.sdrCapture(opt, "game", "headless_stream"))
        }
        hint.put("reason_code", "headless_hdr_unavailable")
        for (state in listOf("expected", "checked_at_launch", "unknown")) {
            hint.put("state", state)
            assertNull(NovaPyroWaveLaunch.sdrCapture(opt, "game", "headless_stream"))
        }
        hint.put("state", "unavailable")
        assertNull(NovaPyroWaveLaunch.sdrCapture(opt, "other", "headless_stream"))
        assertNull(NovaPyroWaveLaunch.sdrCapture(opt, "game", "desktop_display"))
        opt.getJSONObject("topology_resolution").put("requested", "gamescope_stream").put("resolved", "gamescope_stream")
        hint.put("reason_code", "gamescope_build_not_hdr")
        assertEquals("gamescope_build_not_hdr", NovaPyroWaveLaunch.sdrCapture(opt, "game", "gamescope_stream")?.reasonCode)
        assertNull(NovaPyroWaveLaunch.sdrCapture(opt, "game", "headless_stream"))
        opt.remove("topology_resolution")
        assertNull(NovaPyroWaveLaunch.sdrCapture(opt, "game", "headless_stream"))
        opt.put("topology_resolution", JSONObject().put("resolved", "headless_stream")).remove("resolved_profile")
        assertNull(NovaPyroWaveLaunch.sdrCapture(opt, "game", "headless_stream"))
    }

    class LaunchScreen : android.app.Activity() {
        @Suppress("DEPRECATION")
        override fun getDisplay(): android.view.Display = windowManager.defaultDisplay
    }

    @Test fun sdrConsentTravelsInAFreshPlayIntentOnly() {
        val activity = org.robolectric.Robolectric.buildActivity(LaunchScreen::class.java).setup().get()
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(activity)
        prefs.edit().putBoolean("checkbox_enable_hdr", true).commit()
        NovaVideoCodecOverrides.save(activity, "pc", "game", 12, "forcepyrowave")
        fun start(sdr: Boolean, watch: Boolean = false) = com.papi.nova.utils.ServerHelper.createStartIntent(
            activity, com.papi.nova.nvstream.http.NvApp("Game", "game", 12, true), "127.0.0.1",
            47989, 47984, "client", "pc", "PC", false, true, watch, null, null,
            pyrowaveSdrForLaunch = sdr,
        )
        val flag = com.papi.nova.Game.EXTRA_PYROWAVE_SDR_LAUNCH
        assertTrue(start(true).getBooleanExtra(flag, false))
        assertFalse(start(false).hasExtra(flag))
        assertFalse(start(true, watch = true).hasExtra(flag))
        assertTrue(prefs.getBoolean("checkbox_enable_hdr", false))
        if (com.papi.nova.BuildConfig.EXPERIMENTAL_CODECS)
            assertEquals("forcepyrowave", NovaVideoCodecOverrides.load(activity, "pc", "game", 12))
    }

    @Test fun serializeOnlyTheSettledPyroWaveAndRangeForThisMediaRequest() {
        fun query(mask: Int, hdr: Boolean, verb: String = "launch", watch: Boolean = false, worker: String = ""): android.net.Uri {
            val config = StreamConfiguration.Builder().setSupportedVideoFormats(mask).setWorkerProfileId(worker).build()
            val parameters = com.papi.nova.nvstream.http.NvHTTP.videoRangeQuery(config, verb, hdr, watch)
            return android.net.Uri.parse("https://localhost/$verb?appid=12$parameters")
        }
        for ((sdr, tenBit) in listOf(MoonBridge.VIDEO_FORMAT_PYROWAVE to MoonBridge.VIDEO_FORMAT_PYROWAVE_10BIT,
                MoonBridge.VIDEO_FORMAT_PYROWAVE_444 to MoonBridge.VIDEO_FORMAT_PYROWAVE_444_10BIT)) {
            val single = query(sdr, false)
            assertEquals(listOf("0"), single.getQueryParameters("hdrMode"))
            assertEquals("pyrowave", single.getQueryParameter("videoCodec"))
            val next = query(tenBit, true)
            assertEquals(listOf("1"), next.getQueryParameters("hdrMode"))
            assertEquals("pyrowave", next.getQueryParameter("videoCodec"))
            for (existing in listOf(query(sdr, false, "resume"), query(sdr, false, watch = true),
                    query(sdr, false, worker = "space"), query(sdr or MoonBridge.VIDEO_FORMAT_H264, false))) {
                assertNull(existing.getQueryParameter("videoCodec"))
                assertNull(existing.getQueryParameter("hdrMode"))
            }
        }
        val ordinary = query(MoonBridge.VIDEO_FORMAT_H265_MAIN10, true)
        assertEquals("1", ordinary.getQueryParameter("hdrMode"))
        assertNull(ordinary.getQueryParameter("videoCodec"))
    }

    @Test fun capabilityAndSettledCodecOfferRetainUnknownsAndMixedOffers() {
        val host = PolarisCapabilities.CaptureInfo(codecs = listOf("h264", "pyrowave"))
        assertEquals(true, NovaPyroWaveLaunch.hostOffers(host))
        assertEquals(false, NovaPyroWaveLaunch.hostOffers(host.copy(codecs = listOf("h264"))))
        assertNull(NovaPyroWaveLaunch.hostOffers(host.copy(codecs = emptyList())))
        assertEquals(false, NovaPyroWaveLaunch.hostOffers(host.copy(pyrowaveUnavailable =
            PolarisCapabilities.PyrowaveUnavailable("driver", "Driver unavailable"))))
        for (mask in listOf(MoonBridge.VIDEO_FORMAT_PYROWAVE, MoonBridge.VIDEO_FORMAT_PYROWAVE_444,
                MoonBridge.VIDEO_FORMAT_PYROWAVE_10BIT, MoonBridge.VIDEO_FORMAT_PYROWAVE_444_10BIT)) {
            assertTrue(StreamConfiguration.Builder().setSupportedVideoFormats(mask).build().offersOnlyPyroWave())
            assertFalse(StreamConfiguration.Builder().setSupportedVideoFormats(mask or MoonBridge.VIDEO_FORMAT_H264)
                .build().offersOnlyPyroWave())
        }
    }
}
