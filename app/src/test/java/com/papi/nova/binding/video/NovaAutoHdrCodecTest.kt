package com.papi.nova.binding.video

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.papi.nova.binding.video.NovaAutoHdrCodec.DeviceOffer
import com.papi.nova.binding.video.NovaAutoHdrCodec.SCM_HEVC
import com.papi.nova.binding.video.NovaAutoHdrCodec.SCM_HEVC_MAIN10
import com.papi.nova.preferences.GlPreferences
import com.papi.nova.preferences.PreferenceConfiguration.FormatOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList

/**
 * Under Video Codec Auto, Play Setup names the codec the launch will negotiate only when nothing
 * else can run (#528): HEVC, for a device whose HEVC decoder has Main10 HDR10 and a host that
 * advertises HEVC and HEVC Main10. Anything less names nothing, and the host says "checked at launch".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaAutoHdrCodecTest {
    private val main10 = DeviceOffer(hevcDecoder = true, hevcMain10Hdr10 = true)
    private val host = SCM_HEVC or SCM_HEVC_MAIN10 or 0x0001L

    private fun predict(
        format: FormatOption? = FormatOption.AUTO,
        hdr: Boolean = true,
        sdk: Int = 33,
        space: Boolean = false,
        encoder: Boolean = false,
        device: DeviceOffer? = main10,
        modes: Long? = host,
    ) = NovaAutoHdrCodec.predict(format, hdr, sdk, space, encoder, device, modes)

    @Test
    fun autoWithHdrOnAnHevcMain10DeviceAndHostNamesHevc() {
        assertEquals("hevc", predict())
        // The host's AV1 bits change nothing: Auto never offers AV1, so the launch still picks HEVC.
        assertEquals("hevc", predict(modes = host or 0x1000L or 0x2000L))
    }

    @Test
    fun onlyAutoIsPredicted() {
        // A chosen codec is named by the player's own choice (#519), never by this rule.
        for (format in FormatOption.entries.filter { it != FormatOption.AUTO } + listOf(null)) {
            assertEquals("$format", "", predict(format = format))
        }
    }

    @Test
    fun noHdrRequestNamesNothing() {
        assertEquals("", predict(hdr = false))
        // Game does not ask for HDR below Android 7 on the device's own screen.
        assertEquals("", predict(sdk = Build.VERSION_CODES.M))
        assertEquals("hevc", predict(sdk = Build.VERSION_CODES.N))
    }

    @Test
    fun aSpaceOrAPerLaunchEncoderChoiceNamesNothing() {
        assertEquals("", predict(space = true))
        assertEquals("", predict(encoder = true))
    }

    @Test
    fun aDeviceThatCannotDecodeHevcMain10NamesNothing() {
        // Unread: the decoder helper could not be set up as the launch will set it up.
        assertEquals("", predict(device = null))
        // No HEVC decoder: the launch negotiates H.264, which carries no HDR.
        assertEquals("", predict(device = DeviceOffer(hevcDecoder = false, hevcMain10Hdr10 = false)))
        // HEVC without Main10 HDR10: the launch drops HDR before it offers 10-bit.
        assertEquals("", predict(device = DeviceOffer(hevcDecoder = true, hevcMain10Hdr10 = false)))
    }

    @Test
    fun aHostThatDoesNotAdvertiseHevcAndHevcMain10NamesNothing() {
        assertEquals("", predict(modes = null))
        assertEquals("", predict(modes = 0x0001L))
        assertEquals("", predict(modes = SCM_HEVC or 0x0001L))
        assertEquals("", predict(modes = SCM_HEVC_MAIN10 or 0x0001L))
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun resetCodecs() {
        ShadowMediaCodecList.reset()
        GlPreferences.readPreferences(context).apply {
            glRenderer = "Adreno (TM) 740"
            savedFingerprint = Build.FINGERPRINT
        }.writePreferences()
    }

    private fun addHevcDecoder(name: String, vararg profiles: Int) {
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createVideoFormat("video/hevc", 1920, 1080))
            .setProfileLevels(profiles.map { p ->
                MediaCodecInfo.CodecProfileLevel().apply {
                    profile = p
                    level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                }
            }.toTypedArray())
            .setColorFormats(intArrayOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible))
            .build()
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder().setName(name).setIsEncoder(false).setIsVendor(true)
                .setIsHardwareAccelerated(true).setIsSoftwareOnly(false).setCapabilities(caps).build(),
        )
    }

    @Test
    fun theDeviceOfferIsReadFromTheDecoderTheRendererWillChoose() {
        addHevcDecoder(
            "c2.fixture.hevc.decoder",
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain,
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
        )
        assertEquals(DeviceOffer(hevcDecoder = true, hevcMain10Hdr10 = true), NovaAutoHdrCodec.deviceOffer(context, false))
    }

    @Test
    fun anHevcDecoderWithoutMain10Hdr10OffersNoHdr() {
        addHevcDecoder("c2.fixture.hevc.decoder", MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
        assertEquals(DeviceOffer(hevcDecoder = true, hevcMain10Hdr10 = false), NovaAutoHdrCodec.deviceOffer(context, false))
    }

    @Test
    fun noHevcDecoderOffersNone() {
        assertEquals(DeviceOffer(hevcDecoder = false, hevcMain10Hdr10 = false), NovaAutoHdrCodec.deviceOffer(context, false))
    }

    @Test
    fun aGlRendererNotSavedForThisBuildIsNoReading() {
        addHevcDecoder("c2.fixture.hevc.decoder", MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
        GlPreferences.readPreferences(context).apply { savedFingerprint = "another/build" }.writePreferences()
        assertNull(NovaAutoHdrCodec.deviceOffer(context, false))
        GlPreferences.readPreferences(context).apply { glRenderer = ""; savedFingerprint = Build.FINGERPRINT }.writePreferences()
        assertNull(NovaAutoHdrCodec.deviceOffer(context, false))
    }
}
