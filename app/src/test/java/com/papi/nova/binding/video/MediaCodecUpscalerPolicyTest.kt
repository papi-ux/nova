package com.papi.nova.binding.video

import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.papi.nova.nvstream.jni.MoonBridge
import com.papi.nova.preferences.PreferenceConfiguration.ScaleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #352: when a MediaCodec session asks for an output-size buffer, what the renderer admits once it
 * knows the stream, and which decoder output formats send it back to direct output.
 *
 * The decision is pure and tested case by case, and held to PyroWave's (#304) wherever both apply, so
 * the two upscalers can never ask Game for different buffers in the same situation.
 */
class MediaCodecUpscalerPolicyTest {

    private fun decide(
        mode: MediaCodecUpscalerPolicy.Mode = MediaCodecUpscalerPolicy.Mode.SGSR1,
        experimental: Boolean = true,
        pyrowave: Boolean = false,
        hdr: Boolean = false,
        scale: ScaleMode? = ScaleMode.FIT,
        frame: Pair<Int, Int> = 1280 to 720,
        window: Pair<Int, Int> = 1920 to 1080,
    ) = MediaCodecUpscalerPolicy.decide(mode, experimental, pyrowave, hdr, scale, frame.first, frame.second, window.first, window.second)

    @Test fun eligibleFitAndStretchAskForTheOutputSizeWithEitherFilter() {
        for (mode in listOf(MediaCodecUpscalerPolicy.Mode.FSR1, MediaCodecUpscalerPolicy.Mode.SGSR1)) {
            val fit = decide(mode = mode)
            assertEquals(MediaCodecUpscalerPolicy.Reason.ELIGIBLE, fit.reason)
            assertTrue(fit.requested)
            assertEquals(mode, fit.mode)
            assertFalse(fit.stretch)
            assertEquals(1920 to 1080, fit.bufferWidth to fit.bufferHeight)
            assertEquals(1280 to 720, fit.frameWidth to fit.frameHeight)

            val stretch = decide(mode = mode, scale = ScaleMode.STRETCH, window = 2400 to 1080)
            assertTrue(stretch.requested)
            assertTrue(stretch.stretch)
            assertEquals(2400 to 1080, stretch.bufferWidth to stretch.bufferHeight)
        }
        // A missing scale mode is the preference default, fit.
        assertTrue(decide(scale = null).requested)
    }

    @Test fun everyRefusalKeepsTheStreamSizeBufferWithItsOwnReason() {
        val cases = mapOf(
            decide(experimental = false) to MediaCodecUpscalerPolicy.Reason.NOT_EXPERIMENTAL_BUILD,
            decide(mode = MediaCodecUpscalerPolicy.Mode.OFF) to MediaCodecUpscalerPolicy.Reason.DISABLED,
            decide(pyrowave = true) to MediaCodecUpscalerPolicy.Reason.PYROWAVE,
            decide(hdr = true) to MediaCodecUpscalerPolicy.Reason.HDR_OR_10BIT,
            decide(scale = ScaleMode.FILL) to MediaCodecUpscalerPolicy.Reason.FILL_MODE,
            // Native and downscaled streams are never upscaled.
            decide(frame = 1920 to 1080) to MediaCodecUpscalerPolicy.Reason.NOT_UPSCALING,
            decide(frame = 2560 to 1440) to MediaCodecUpscalerPolicy.Reason.NOT_UPSCALING,
            decide(frame = 2400 to 720, scale = ScaleMode.STRETCH) to MediaCodecUpscalerPolicy.Reason.NOT_UPSCALING,
            decide(frame = 1280 to 1080, scale = ScaleMode.STRETCH) to MediaCodecUpscalerPolicy.Reason.NOT_UPSCALING,
            decide(window = 0 to 0) to MediaCodecUpscalerPolicy.Reason.NOT_UPSCALING,
            decide(frame = 0 to 720) to MediaCodecUpscalerPolicy.Reason.NOT_UPSCALING,
        )
        for ((decision, reason) in cases) {
            assertEquals(decision.toString(), reason, decision.reason)
            assertFalse(decision.toString(), decision.requested)
            assertEquals(decision.frameWidth to decision.frameHeight, decision.bufferWidth to decision.bufferHeight)
        }
        // A release build ignores the setting whatever it holds, and checks that before anything else.
        assertEquals(
            MediaCodecUpscalerPolicy.Reason.NOT_EXPERIMENTAL_BUILD,
            decide(experimental = false, mode = MediaCodecUpscalerPolicy.Mode.FSR1, hdr = true).reason,
        )
        assertFalse(MediaCodecUpscalerPolicy.Decision.notRequested().requested)
        assertEquals(MediaCodecUpscalerPolicy.Reason.NOT_EVALUATED, MediaCodecUpscalerPolicy.Decision.notRequested().reason)
    }

    @Test fun aFittedBufferKeepsTheFramesAspectAndStretchFillsTheWindow() {
        // Fit asks for StreamContainer's measured size, letterboxed; stretch asks for the window.
        val fit = decide(frame = 1280 to 1024, window = 1920 to 1080)
        // 1280x1024 fitted into 1920x1080 is 1350x1080: bigger both ways, same aspect, so eligible.
        assertTrue(fit.toString(), fit.requested)
        assertEquals(1350 to 1080, fit.bufferWidth to fit.bufferHeight)
        val stretch = decide(frame = 1280 to 1024, window = 1920 to 1080, scale = ScaleMode.STRETCH)
        assertTrue(stretch.requested)
        assertEquals(1920 to 1080, stretch.bufferWidth to stretch.bufferHeight)
    }

    @Test fun theBufferIsAlwaysTheOnePyroWaveWouldAskForInTheSameSituation() {
        val frames = listOf(1280 to 720, 960 to 540, 1280 to 800, 1600 to 900, 854 to 480, 1920 to 1080, 1280 to 1024, 3 to 2)
        val windows = listOf(1920 to 1080, 2400 to 1080, 1920 to 1200, 2560 to 1600, 1080 to 2400, 1280 to 720)
        val modes = listOf(ScaleMode.FIT, ScaleMode.STRETCH, ScaleMode.FILL, null)
        var compared = 0
        for (frame in frames) for (window in windows) for (scale in modes) {
            val ours = decide(scale = scale, frame = frame, window = window)
            val theirs = PyroWaveScalerPolicy.decide(true, true, true, false, scale, frame.first, frame.second, window.first, window.second)
            val case = "$frame in $window, $scale"
            assertEquals(case, theirs.requested, ours.requested)
            assertEquals(case, theirs.bufferWidth to theirs.bufferHeight, ours.bufferWidth to ours.bufferHeight)
            assertEquals(case, theirs.reason.name, ours.reason.name)
            compared++
        }
        assertEquals(frames.size * windows.size * modes.size, compared)
    }

    @Test fun theModeIsReadStrictlyAndAnythingUnknownIsOff() {
        assertEquals(MediaCodecUpscalerPolicy.Mode.FSR1, MediaCodecUpscalerPolicy.Mode.fromPreference("fsr1"))
        assertEquals(MediaCodecUpscalerPolicy.Mode.SGSR1, MediaCodecUpscalerPolicy.Mode.fromPreference("sgsr1"))
        assertEquals(MediaCodecUpscalerPolicy.Mode.OFF, MediaCodecUpscalerPolicy.Mode.fromPreference("off"))
        for (value in listOf(null, "", "FSR1", "fsr", "sgsr", "bilinear", "true")) {
            assertEquals(value.toString(), MediaCodecUpscalerPolicy.Mode.OFF, MediaCodecUpscalerPolicy.Mode.fromPreference(value))
        }
    }

    private val eligible = decide(mode = MediaCodecUpscalerPolicy.Mode.FSR1)

    @Test fun onlyEightBitMediaCodecStreamsTheRightWayUpAtTheSizedFrameAreAdmitted() {
        for (format in listOf(MoonBridge.VIDEO_FORMAT_H264, MoonBridge.VIDEO_FORMAT_H265, MoonBridge.VIDEO_FORMAT_AV1_MAIN8)) {
            assertNull(Integer.toHexString(format), MediaCodecUpscalerPolicy.admit(eligible, format, 1280, 720, false))
        }
        val refused = mapOf(
            MediaCodecUpscalerPolicy.admit(eligible, MoonBridge.VIDEO_FORMAT_H265_MAIN10, 1280, 720, false) to
                MediaCodecUpscalerPolicy.Fallback.STREAM_FORMAT,
            MediaCodecUpscalerPolicy.admit(eligible, MoonBridge.VIDEO_FORMAT_AV1_MAIN10, 1280, 720, false) to
                MediaCodecUpscalerPolicy.Fallback.STREAM_FORMAT,
            MediaCodecUpscalerPolicy.admit(eligible, MoonBridge.VIDEO_FORMAT_PYROWAVE, 1280, 720, false) to
                MediaCodecUpscalerPolicy.Fallback.STREAM_FORMAT,
            MediaCodecUpscalerPolicy.admit(eligible, 0, 1280, 720, false) to MediaCodecUpscalerPolicy.Fallback.STREAM_FORMAT,
            MediaCodecUpscalerPolicy.admit(eligible, MoonBridge.VIDEO_FORMAT_H265, 720, 1280, true) to
                MediaCodecUpscalerPolicy.Fallback.ROTATED_DECODE,
            MediaCodecUpscalerPolicy.admit(eligible, MoonBridge.VIDEO_FORMAT_H265, 1920, 1080, false) to
                MediaCodecUpscalerPolicy.Fallback.STREAM_SIZE,
            MediaCodecUpscalerPolicy.admit(eligible, MoonBridge.VIDEO_FORMAT_H265, 1280, 800, false) to
                MediaCodecUpscalerPolicy.Fallback.STREAM_SIZE,
        )
        for ((got, expected) in refused) assertEquals(expected, got)
    }

    @Test fun theVisibleSizeIsTheCropWhenTheDecoderGivesOne() {
        assertEquals(1280 to 720, MediaCodecUpscalerPolicy.visibleSize(1280, 736, 0, 0, 1279, 719))
        assertEquals(1920 to 1080, MediaCodecUpscalerPolicy.visibleSize(1920, 1088, 0, 0, 1919, 1079))
        assertEquals(1280 to 720, MediaCodecUpscalerPolicy.visibleSize(1280, 720, null, null, null, null))
        // Half a crop rectangle is no crop rectangle.
        assertEquals(1920 to 1088, MediaCodecUpscalerPolicy.visibleSize(1920, 1088, null, 0, 1919, null))
    }

    @Test fun hdrTenBitAndResizedOutputFormatsAreRefused() {
        val ok = MediaCodecUpscalerPolicy.outputFormatRefusal(
            1280, 720, 1280, 720, MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
        )
        assertNull(ok)
        assertNull(MediaCodecUpscalerPolicy.outputFormatRefusal(1280, 720, 1280, 720, null, null))
        assertEquals(
            MediaCodecUpscalerPolicy.Fallback.OUTPUT_FORMAT,
            MediaCodecUpscalerPolicy.outputFormatRefusal(1280, 720, 1280, 720, MediaFormat.COLOR_TRANSFER_ST2084, null),
        )
        assertEquals(
            MediaCodecUpscalerPolicy.Fallback.OUTPUT_FORMAT,
            MediaCodecUpscalerPolicy.outputFormatRefusal(1280, 720, 1280, 720, MediaFormat.COLOR_TRANSFER_HLG, null),
        )
        assertEquals(
            MediaCodecUpscalerPolicy.Fallback.OUTPUT_FORMAT,
            MediaCodecUpscalerPolicy.outputFormatRefusal(
                1280, 720, 1280, 720, null, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010,
            ),
        )
        assertEquals(
            MediaCodecUpscalerPolicy.Fallback.OUTPUT_SIZE_CHANGED,
            MediaCodecUpscalerPolicy.outputFormatRefusal(1280, 720, 1920, 1080, null, null),
        )
        // An aligned buffer without a crop rectangle is not the frame the filter was built for.
        assertEquals(
            MediaCodecUpscalerPolicy.Fallback.OUTPUT_SIZE_CHANGED,
            MediaCodecUpscalerPolicy.outputFormatRefusal(1280, 720, 1280, 736, null, null),
        )
    }

    @Test fun everyReasonTheOverlayCanMeetHasASentenceAndOffSaysNothing() {
        for (fallback in MediaCodecUpscalerPolicy.Fallback.entries) {
            assertNotNull(fallback.name, MediaCodecUpscalerPolicy.reasonText(MediaCodecUpscalerPolicy.Reason.ELIGIBLE, fallback))
        }
        for (reason in MediaCodecUpscalerPolicy.Reason.entries) {
            val text = MediaCodecUpscalerPolicy.reasonText(reason, null)
            val silent = reason in setOf(
                MediaCodecUpscalerPolicy.Reason.ELIGIBLE,
                MediaCodecUpscalerPolicy.Reason.DISABLED,
                MediaCodecUpscalerPolicy.Reason.NOT_EXPERIMENTAL_BUILD,
            )
            assertEquals(reason.name, silent, text == null)
        }
        // A fallback explains more than the decision that preceded it.
        assertEquals(
            MediaCodecUpscalerPolicy.reasonText(MediaCodecUpscalerPolicy.Reason.HDR_OR_10BIT, null),
            MediaCodecUpscalerPolicy.reasonText(MediaCodecUpscalerPolicy.Reason.ELIGIBLE, MediaCodecUpscalerPolicy.Fallback.OUTPUT_FORMAT),
        )
        assertEquals(
            MediaCodecUpscalerPolicy.reasonText(MediaCodecUpscalerPolicy.Reason.ELIGIBLE, MediaCodecUpscalerPolicy.Fallback.SLOW),
            MediaCodecUpscalerPolicy.reasonText(MediaCodecUpscalerPolicy.Reason.ELIGIBLE, MediaCodecUpscalerPolicy.Fallback.OVERLOADED),
        )
    }

    @Test fun theSessionLineSaysWhatWasAskedAndWhatHappened() {
        assertEquals(
            "MediaCodec upscaler: asked for FSR 1 (fit) from 1280x720 into 1920x1080 for a 1920x1080 window at the start; " +
                "renderer FSR 1 active",
            MediaCodecUpscalerPolicy.describe(eligible, true, null),
        )
        assertEquals(
            "MediaCodec upscaler: asked for FSR 1 (fit) from 1280x720 into 1920x1080 for a 1920x1080 window at the start; " +
                "renderer direct output (SLOW)",
            MediaCodecUpscalerPolicy.describe(eligible, false, MediaCodecUpscalerPolicy.Fallback.SLOW),
        )
        assertEquals(
            "MediaCodec upscaler: kept the stream-size buffer (NOT_UPSCALING) for a 1920x1080 window at the start; " +
                "renderer direct output",
            MediaCodecUpscalerPolicy.describe(decide(frame = 1920 to 1080), false, null),
        )
        // An unconfirmed release is a failed session, never described as direct output.
        val unreleased = MediaCodecUpscalerPolicy.describe(eligible, false, MediaCodecUpscalerPolicy.Fallback.INIT_TIMEOUT, true)
        assertEquals(
            "MediaCodec upscaler: asked for FSR 1 (fit) from 1280x720 into 1920x1080 for a 1920x1080 window at the start; " +
                "renderer stream surface " +
                "not confirmed released (INIT_TIMEOUT); the session fails",
            unreleased,
        )
        assertFalse(unreleased.contains("direct output"))
        // A decision never made against a window says nothing about one.
        assertEquals(
            "MediaCodec upscaler: kept the stream-size buffer (NOT_EVALUATED); renderer direct output",
            MediaCodecUpscalerPolicy.describe(MediaCodecUpscalerPolicy.Decision.notRequested(), false, null),
        )
        // The window is the one the decision was made against, which a later rotation does not change.
        val upright = decide(frame = 1920 to 1080, window = 1080 to 2400)
        assertEquals(MediaCodecUpscalerPolicy.Reason.NOT_UPSCALING, upright.reason)
        assertEquals(1080 to 2400, upright.windowWidth to upright.windowHeight)
    }
}
