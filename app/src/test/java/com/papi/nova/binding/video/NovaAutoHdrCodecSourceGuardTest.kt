package com.papi.nova.binding.video

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [NovaAutoHdrCodec] names HEVC for an Auto HDR launch because of how the renderer and Game build
 * the offer (#528). It mirrors those rules rather than sharing them, so a change to any of them must
 * revisit the prediction, or Play Setup would promise HDR for a codec the launch does not pick. Each
 * check names the rule it pins.
 */
class NovaAutoHdrCodecSourceGuardTest {
    private val renderer = File("src/main/java/com/papi/nova/binding/video/MediaCodecDecoderRenderer.kt").readText()
    private val game = File("src/main/java/com/papi/nova/Game.kt").readText()

    private fun body(source: String, start: String, length: Int = 1600): String {
        val at = source.indexOf(start)
        assertTrue("missing: $start", at >= 0)
        return source.substring(at, minOf(source.length, at + length))
    }

    @Test
    fun autoOffersNoAv1() {
        val av1 = body(renderer, "private fun findAv1Decoder(")
        assertTrue(
            "the renderer looks for an AV1 decoder only when Video Codec is AV1",
            av1.contains("if (prefs.videoFormat != PreferenceConfiguration.FormatOption.FORCE_AV1) {\n            return null"),
        )
    }

    @Test
    fun anHdrLaunchTakesTheProbableSafeHevcDecoderPastTheAllowList() {
        val hevc = body(renderer, "private fun findHevcDecoder(")
        assertTrue(hevc.contains("MediaCodecHelper.findProbableSafeDecoder(\"video/hevc\", -1)"))
        assertTrue("HDR keeps a decoder off the allow list", hevc.contains("} else if (requestedHdr) {"))
        assertTrue(renderer.contains("hevcDecoder = findHevcDecoder(prefs, meteredData, requestedHdr)"))
        assertTrue(
            "Main10 is read from the decoder's HEVC Main10 HDR10 profile",
            body(renderer, "override val isHevcMain10Hdr10Supported").contains("HEVCProfileMain10HDR10"),
        )
    }

    @Test
    fun gameOffersHevcMain10OnlyForAnHdrLaunchWithThatDecoder() {
        assertTrue(game.contains("if (willStreamHdr && decoderRenderer!!.isHevcMain10Hdr10Supported)"))
        assertTrue(game.contains("supportedVideoFormats = supportedVideoFormats or MoonBridge.VIDEO_FORMAT_H265_MAIN10"))
        assertTrue("HDR is dropped without a Main10 decoder", game.contains("if (willStreamHdr && !decoderRenderer!!.isHdr10Supported)"))
    }

    @Test
    fun gameSetsUpTheDecoderHelperAsThePredictionDoes() {
        // The same saved GL renderer, and the stability preference from the launch's profile.
        assertTrue(game.contains("MediaCodecHelper.initialize(this, glPrefs!!.glRenderer)"))
        assertTrue(game.contains("launchProfilePreference.equals(\"stability\", ignoreCase = true)"))
    }
}
