package com.papi.nova.nvstream

import android.content.Intent
import com.papi.nova.Game
import com.papi.nova.nvstream.LoopbackGameStreamHost.Companion.launchOf
import com.papi.nova.nvstream.LoopbackGameStreamHost.Companion.serverInfo
import com.papi.nova.nvstream.LoopbackGameStreamHost.Companion.startApp
import com.papi.nova.nvstream.http.NvApp
import com.papi.nova.nvstream.jni.MoonBridge
import com.papi.nova.preferences.PreferenceConfiguration.FormatOption
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [com.papi.nova.shadows.ShadowMoonBridge::class])
class PyroWaveSdrSessionTest {
    @Test fun consentFollowsOnlyTheAcceptedOwnerSessionThroughResumeAndReconnect() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val app = NvApp("Game", "game-7", 7, true)
        val sdr = MoonBridge.VIDEO_FORMAT_PYROWAVE or MoonBridge.VIDEO_FORMAT_PYROWAVE_444
        val hdr = MoonBridge.VIDEO_FORMAT_PYROWAVE_10BIT or MoonBridge.VIDEO_FORMAT_PYROWAVE_444_10BIT
        var running = false
        var token = "session-A"
        LoopbackGameStreamHost { req ->
            when (req.path) {
                "serverinfo" -> serverInfo(0, if (running) 7 else 0, app.appUUID.takeIf { running },
                    token.takeIf { running }, running).replace("<ServerCodecModeSupport>259", "<ServerCodecModeSupport>33554945")
                "launch" -> { running = true; "<root status_code=\"200\"><gamesession>1</gamesession><sessionToken>$token</sessionToken></root>" }
                "resume" -> "<root status_code=\"200\"><resume>1</resume><sessionToken>$token</sessionToken></root>"
                else -> null
            }
        }.use { host ->
            val play = Intent().putExtra(Game.EXTRA_UNIQUEID, "synthetic-client")
                .putExtra(Game.EXTRA_APP_ID, 7).putExtra(Game.EXTRA_APP_UUID, app.appUUID)
            val resume = Intent(play).putExtra(Game.EXTRA_RESUME_EXISTING, true)
                .putExtra(Game.EXTRA_EXPECTED_SESSION_TOKEN, token).putExtra(Game.EXTRA_EXPECTED_SESSION_OWNED, true)
            fun retained(i: Intent) = PyroWaveSdrSessions(context).appliesToResume(i, host.certificate, FormatOption.FORCE_PYROWAVE)
            fun run(i: Intent, consent: Boolean = false): Boolean {
                val existing = i.getBooleanExtra(Game.EXTRA_RESUME_EXISTING, false)
                val range = retained(i)
                val config = launchOf(app).setSupportedVideoFormats(if (consent || range) sdr else hdr)
                    .setPyrowaveSdrForLaunch(consent).setExplicitSdr(range).setResumeExistingOnly(existing)
                    .setExpectedSession(i.getStringExtra(Game.EXTRA_EXPECTED_SESSION_TOKEN), true).build()
                return startApp(host.connection(config))
            }
            assertFalse(retained(resume))
            assertTrue(run(play, consent = true))
            assertEquals("0", host.requests.last().query["hdrMode"])
            assertEquals("pyrowave", host.requests.last().query["videoCodec"])
            for (i in listOf(resume, Intent(resume).putExtra(Game.EXTRA_RECONNECT_ATTEMPT, 1))) {
                assertTrue(retained(i))
                assertTrue(run(i))
                assertEquals("resume", host.requests.last().path)
                assertEquals("0", host.requests.last().query["hdrMode"])
            }
            assertFalse(retained(Intent(resume).putExtra(Game.EXTRA_WATCH_ONLY, true)))
            assertFalse(retained(Intent(resume).putExtra(Game.EXTRA_EXPECTED_SESSION_OWNED, false)))
            assertFalse(retained(Intent(resume).putExtra(Game.EXTRA_EXPECTED_SESSION_TOKEN, "session-B")))
            assertFalse(retained(Intent(resume).putExtra(Game.EXTRA_APP_UUID, "other-game")))
            assertFalse(retained(Intent(resume).putExtra(Game.EXTRA_UNIQUEID, "other-client")))
            assertFalse(PyroWaveSdrSessions(context).appliesToResume(resume, null, FormatOption.FORCE_PYROWAVE))
            assertFalse(PyroWaveSdrSessions(context).appliesToResume(resume, host.certificate, FormatOption.FORCE_HEVC))
            val disk = context.getSharedPreferences("nova_pyrowave_sdr_sessions", android.content.Context.MODE_PRIVATE)
            assertTrue(disk.all.isNotEmpty())
            assertTrue(disk.all.all { (key,value) -> key.matches(Regex("[0-9a-f]{64}")) && value.toString().matches(Regex("[0-9a-f]{64}")) })
            val cold = PyroWaveSdrSessions(context)
            assertTrue(cold.appliesToResume(resume, host.certificate, FormatOption.FORCE_PYROWAVE))
            cold.ended(host.certificate, "synthetic-client", 7, "game-7", "other-token")
            assertTrue(retained(resume))
            token = "session-B"
            assertFalse(run(resume))
            assertEquals("serverinfo", host.requests.last().path)
            assertFalse(retained(resume))
            running = false
            assertFalse(retained(play))
            assertTrue(run(play))
            assertEquals("launch", host.requests.last().path)
            assertEquals("1", host.requests.last().query["hdrMode"])
            assertEquals("pyrowave", host.requests.last().query["videoCodec"])
            PyroWaveSdrSessions(context).accepted(host.certificate, "synthetic-client", 7, "game-7", "session-A")
            PyroWaveSdrSessions(context).ended(host.certificate, "synthetic-client", 7, "game-7", "session-A")
            assertFalse(retained(resume))
            assertTrue(host.cancels().isEmpty())
        }
    }
}
