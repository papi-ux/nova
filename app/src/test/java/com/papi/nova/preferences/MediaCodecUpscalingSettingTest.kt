package com.papi.nova.preferences

import android.content.Context
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.papi.nova.BuildConfig
import com.papi.nova.R
import com.papi.nova.binding.video.MediaCodecUpscalerPolicy
import com.papi.nova.shadows.ShadowMoonBridge
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #352: Client upscaling, off by default, chosen only where the build offers it, and worded as the
 * shared #348-#352 contract words it.
 */
@Config(sdk = [33], shadows = [ShadowMoonBridge::class])
@RunWith(RobolectricTestRunner::class)
class MediaCodecUpscalingSettingTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun clearDefaultPreferences() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    private fun modeFor(value: String?): MediaCodecUpscalerPolicy.Mode {
        val editor = PreferenceManager.getDefaultSharedPreferences(context).edit()
        if (value == null) editor.remove(PreferenceConfiguration.MEDIACODEC_UPSCALING_PREF_STRING)
        else editor.putString(PreferenceConfiguration.MEDIACODEC_UPSCALING_PREF_STRING, value)
        editor.commit()
        return PreferenceConfiguration.readPreferences(context).mediaCodecUpscaling
    }

    @Test fun itIsOffUntilChosenAndHonouredOnlyWhereTheBuildOffersIt() {
        assertEquals(MediaCodecUpscalerPolicy.Mode.OFF, modeFor(null))
        assertEquals(MediaCodecUpscalerPolicy.Mode.OFF, modeFor("off"))
        assertEquals(MediaCodecUpscalerPolicy.Mode.OFF, modeFor("something else"))
        val offered = { mode: MediaCodecUpscalerPolicy.Mode ->
            if (BuildConfig.EXPERIMENTAL_CODECS) mode else MediaCodecUpscalerPolicy.Mode.OFF
        }
        assertEquals(offered(MediaCodecUpscalerPolicy.Mode.FSR1), modeFor("fsr1"))
        assertEquals(offered(MediaCodecUpscalerPolicy.Mode.SGSR1), modeFor("sgsr1"))
    }

    @Test fun thePyroWaveSettingKeepsItsOwnMeaning() {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(PreferenceConfiguration.MEDIACODEC_UPSCALING_PREF_STRING, "sgsr1")
            .commit()
        assertFalse(PreferenceConfiguration.readPreferences(context).pyrowaveSgsr1)
    }

    @Test fun theRowIsAnInPlaceChoiceOfThreeAppliedFromTheNextStream() {
        val definition = NovaSettingDefinitions.load(context).require(PreferenceConfiguration.MEDIACODEC_UPSCALING_PREF_STRING)
        assertEquals("Client upscaling", definition.title)
        assertEquals("For a stream smaller than this screen. Uses extra GPU work.", definition.summary)
        assertEquals("category_stream_quality", definition.categoryKey)
        assertEquals(NovaSettingType.Select, definition.type)
        assertEquals(NovaSettingValue.StringValue(PreferenceConfiguration.DEFAULT_MEDIACODEC_UPSCALING), definition.defaultValue)
        assertEquals(listOf("off", "fsr1", "sgsr1"), definition.options.map { it.value })
        assertEquals(listOf("Off", "FSR 1", "SGSR 1"), definition.options.map { it.label })
        assertEquals(MediaCodecUpscalerPolicy.Mode.entries.map { it.preference }, definition.options.map { it.value })
        assertEquals(NovaSettingApplyTiming.NextStream, definition.applyTiming)
        assertEquals(NovaSelectPresentation.InPlace, definition.selectPresentation)
    }

    @Test fun itIsHiddenWhereTheBuildDoesNotOfferIt() {
        val visible = NovaSettingsAvailability.filter(context, NovaSettingDefinitions.load(context))
            .find(PreferenceConfiguration.MEDIACODEC_UPSCALING_PREF_STRING) != null
        assertEquals(BuildConfig.EXPERIMENTAL_CODECS, visible)
    }

    @Test fun theCopyMakesNoClaimItCannotYetBackUp() {
        val strings = File("src/main/res/values/nova_upscaling.xml").readText()
        assertFalse(Regex("(?i)sharper|faster|better|lower latency|less power|battery").containsMatchIn(strings))
        // The reasons the contract names, word for word.
        for ((id, text) in mapOf(
            R.string.mediacodec_upscaling_reason_screen_size to "The stream is not smaller than the window at launch",
            R.string.mediacodec_upscaling_reason_hdr to "HDR and 10-bit play directly",
            R.string.mediacodec_upscaling_reason_gpu_check to "This device's GPU check failed",
            R.string.mediacodec_upscaling_reason_size_changed to "Stopped after the picture size changed",
            R.string.mediacodec_upscaling_reason_fell_behind to "Stopped after client upscaling fell behind; reconnect to retry",
        )) assertEquals(text, context.getString(id))
        // The time is named for what it measures: hand-over to GPU completion, waits included, an estimate.
        val handover = context.getString(R.string.perf_overlay_mediacodec_upscaling_handover, 1.25f, 3L)
        assertTrue(handover.contains("from hand-over to GPU completion"))
        assertTrue(handover.contains("(estimate, waits included)"))
        assertFalse(handover.contains("GPU pass"))
        assertEquals("The decoder's picture layout isn't supported", context.getString(R.string.mediacodec_upscaling_reason_transform))
    }
}
