package com.papi.nova.manager

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.display.DeviceProductInfo
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import com.papi.nova.api.PolarisApiClient
import com.papi.nova.api.DisplayPreviewSession
import com.papi.nova.manager.AndroidDisplayPreview.Connection
import com.papi.nova.manager.AndroidDisplayPreview.Device
import com.papi.nova.manager.AndroidDisplayPreview.Panel
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidDisplayPreviewTest {
    private val app: Context get() = ApplicationProvider.getApplicationContext()
    private val upper = Panel(Display.DEFAULT_DISPLAY, 1920, 1080, Connection.BUILTIN)
    private val lower = Panel(4, 1240, 1080, Connection.UNKNOWN)
    private val dock = Panel(7, 1080, 1920, Connection.EXTERNAL)

    @Test fun thorCompanionFollowsTheShowingRoleAndPanel() {
        ShadowBuild.setModel("AYN Thor")
        val thor = AndroidDisplayPreview.device(app)
        assertEquals(Device("handheld", "AYN Thor", true), thor)
        val top = AndroidDisplayPreview.build(thor, upper, lower)
        assertEquals("upper", top.getString("output"))
        assertTrue(top.getBoolean("companion"))
        val bottom = AndroidDisplayPreview.build(thor, lower, upper)
        assertEquals("lower", bottom.getString("output"))
        assertEquals(1240, bottom.getInt("width"))
        assertTrue(bottom.getBoolean("companion"))
        assertFalse(AndroidDisplayPreview.build(thor, lower, null).getBoolean("companion"))
        assertFalse(AndroidDisplayPreview.build(thor, lower, lower).getBoolean("companion"))
        assertFalse(AndroidDisplayPreview.build(thor, upper, dock).getBoolean("companion"))
        assertEquals("lower", AndroidDisplayPreview.build(thor, lower.copy(id = 9, connection = Connection.BUILTIN), null).getString("output"))
        assertEquals("external", AndroidDisplayPreview.build(thor, lower.copy(connection = Connection.EXTERNAL), null).getString("output"))
        assertEquals("unknown", AndroidDisplayPreview.build(thor, lower.copy(id = 9), null).getString("output"))
        assertFalse(AndroidDisplayPreview.build(thor, upper, lower.copy(id = 9)).has("companion"))
    }

    @Test fun retroidKeepsItsDeviceIdentityWhenDocked() {
        ShadowBuild.setManufacturer("Moorechip")
        ShadowBuild.setModel("Retroid Pocket 6")
        val retroid = AndroidDisplayPreview.device(app)
        val builtin = AndroidDisplayPreview.build(retroid, upper.copy(connection = Connection.UNKNOWN), null)
        assertEquals("builtin", builtin.getString("output"))
        val wired = AndroidDisplayPreview.build(retroid, dock, upper)
        assertEquals("external", wired.getString("output"))
        assertEquals("handheld", wired.getString("device_class"))
        assertEquals("Retroid Pocket 6", wired.getString("model"))
        assertEquals(1080, wired.getInt("width"))
        assertEquals(1920, wired.getInt("height"))
        assertFalse(wired.has("companion"))
    }

    @Test fun physicalModeUsesTheActivePresentationOrientationAndReportedSinkConnection() {
        val display = Mockito.mock(Display::class.java)
        val mode = Mockito.mock(Display.Mode::class.java)
        val sink = Mockito.mock(DeviceProductInfo::class.java)
        Mockito.`when`(display.isValid).thenReturn(true)
        Mockito.`when`(display.displayId).thenReturn(7)
        Mockito.`when`(display.mode).thenReturn(mode)
        Mockito.`when`(mode.physicalWidth).thenReturn(3840)
        Mockito.`when`(mode.physicalHeight).thenReturn(2160)
        Mockito.doAnswer { it.getArgument<Point>(0).set(1080, 1920) }.`when`(display).getRealSize(Mockito.any() ?: Point())
        Mockito.`when`(display.deviceProductInfo).thenReturn(sink)
        Mockito.`when`(sink.connectionToSinkType).thenReturn(DeviceProductInfo.CONNECTION_TO_SINK_DIRECT)
        assertEquals(Panel(7, 2160, 3840, Connection.EXTERNAL), AndroidDisplayPreview.panel(display))
        Mockito.`when`(sink.connectionToSinkType).thenReturn(DeviceProductInfo.CONNECTION_TO_SINK_BUILT_IN)
        assertEquals(Panel(7, 2160, 3840, Connection.BUILTIN), AndroidDisplayPreview.panel(display))
        Mockito.`when`(display.isValid).thenReturn(false)
        assertNull(AndroidDisplayPreview.panel(display))
    }

    @Test fun tvDeviceRequiresPlatformEvidence() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        val tv = AndroidDisplayPreview.device(app)
        assertEquals("tv", tv.deviceClass)
        assertEquals("tv", AndroidDisplayPreview.build(tv, upper, null).getString("output"))
        assertEquals("external", AndroidDisplayPreview.build(tv, dock, null).getString("output"))
    }

    @Test @Config(qualifiers = "sw360dp-w360dp-h800dp") fun touchscreenPhone() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN, true)
        assertEquals("phone", AndroidDisplayPreview.device(app).deviceClass)
    }

    @Test @Config(qualifiers = "sw720dp-w720dp-h1280dp") fun touchscreenTablet() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN, true)
        assertEquals("tablet", AndroidDisplayPreview.device(app).deviceClass)
    }

    @Test fun missingEvidenceStaysUnknown() {
        ShadowBuild.setModel("unknown")
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN, false)
        val device = AndroidDisplayPreview.device(app)
        val missing = AndroidDisplayPreview.build(device, null, null)
        assertEquals("unknown", missing.getString("device_class"))
        assertEquals("unknown", missing.getString("output"))
        assertEquals(2, missing.length())
        val partial = AndroidDisplayPreview.build(device, dock.copy(height = 0), null)
        assertFalse(partial.has("width"))
        assertFalse(partial.has("height"))
    }

    @Test @Config(qualifiers = "w1080dp-h1920dp-mdpi") fun ordinaryCapabilitiesSyncKeepsStreamSizeAndRequiresTheSameLiveSession() {
        ShadowBuild.setManufacturer("Moorechip")
        ShadowBuild.setModel("Retroid Pocket 6")
        val screen = (app.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
        val capabilities = StreamSyncManager.buildDeviceCapabilities(app, screen, null, 1, true, false)
        val preview = StreamSyncManager.capabilitiesForDisplay(capabilities, AndroidDisplayPreview.device(app), screen, null)
        assertFalse(capabilities.has("display_preview"))
        val observation = preview.getJSONObject("display_preview")
        assertEquals("builtin", observation.getString("output"))
        assertTrue(observation.getInt("height") > observation.getInt("width"))
        val applied = StreamSyncManager.buildAppliedStreamSettings(18000, 1280, 720, 60f, 60f, false, false, 1, null, false)
        val api = PolarisApiClient(app, "fixture.invalid")
        val posts = mutableListOf<JSONObject>()
        val status = JSONObject("""{"state":"streaming","streaming_active":true,"shutdown_requested":false,
            "session_token":"fixture-token","app_session_id":"fixture-app","session_generation":41,
            "client_role":"owner","owned_by_client":true,"viewer_count":0,"controls":{"host_tuning_allowed":true}}""")
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/polaris/v1/session/status" -> status.toString()
                "/polaris/v1/client-settings" -> {
                    assertEquals("POST", request.method)
                    posts += JSONObject(Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
                    "{}"
                }
                else -> error("Unexpected path ${request.url.encodedPath}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        PolarisApiClient::class.java.getDeclaredField("client").apply { isAccessible = true }.set(api, http)
        api.reportClientSettings(deviceCapabilities = capabilities, appliedStreamSettings = applied)
        val before = posts.last()
        api.reportClientSettings(deviceCapabilities = preview, appliedStreamSettings = applied)
        assertFalse(posts.last().has("app_session_id"))
        val observed = requireNotNull(api.getSessionStatus())
        fun send(token: String = "fixture-token") = api.reportClientSettings(deviceCapabilities = preview,
            appliedStreamSettings = applied, displaySession = DisplayPreviewSession.capture(observed, token, watch = false))
        send()
        val after = posts.last()
        assertEquals("fixture-app", after.getString("app_session_id"))
        assertEquals(41, after.getLong("session_generation"))
        assertEquals(720, after.getJSONObject("applied_stream_settings").getInt("height"))
        val legacy = JSONObject(after.toString())
        legacy.remove("app_session_id")
        legacy.remove("session_generation")
        legacy.getJSONObject("device_capabilities").remove("display_preview")
        assertEquals(before.toString(), legacy.toString())
        println("Android before $before")
        println("Android after $after")
        send("previous-launch")
        assertFalse(posts.last().has("session_generation"))
        val previousPosts = posts.size
        status.put("session_generation", 42)
        api.getSessionStatus()
        send()
        assertEquals(previousPosts, posts.size)
        status.put("session_generation", 41).put("owned_by_client", false).put("client_role", "viewer")
        api.getSessionStatus()
        send()
        assertEquals(previousPosts, posts.size)
        val viewer = api.sessionStatusUpdates.value
        assertNull(DisplayPreviewSession.capture(viewer, "fixture-token", watch = false))
        api.reportClientSettings(deviceCapabilities = preview, displaySession = DisplayPreviewSession.capture(viewer, "fixture-token", watch = true))
        assertEquals(41, posts.last().getLong("session_generation"))
    }
}
