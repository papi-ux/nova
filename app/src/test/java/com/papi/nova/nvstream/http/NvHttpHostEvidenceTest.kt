package com.papi.nova.nvstream.http

import com.papi.nova.hosts.NovaHostFeature
import com.papi.nova.hosts.NovaHostFeatureState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The host evidence NvHTTP reads from a real serverinfo reply (#348): what each field was, and
 * whether it was sent at all. The values the rest of Nova reads from the same reply are unchanged.
 */
@Config(sdk = [33])
@RunWith(RobolectricTestRunner::class)
class NvHttpHostEvidenceTest {
    private fun serverInfo(extra: String) = """
        <root status_code="200">
          <hostname>gaming-pc</hostname>
          <appversion>7.1.431.-1</appversion>
          <uniqueid>host-1</uniqueid>
          <PairStatus>1</PairStatus>
          <state>SUNSHINE_SERVER_FREE</state>
          $extra
        </root>
    """.trimIndent()

    @Test
    fun readsPermissionsDisplayAndCommandsAsTheHostSentThem() {
        val info = serverInfo(
            """
            <Permission>50331648</Permission>
            <VirtualDisplayCapable>true</VirtualDisplayCapable>
            <VirtualDisplayDriverReady>false</VirtualDisplayDriverReady>
            <ServerCommand>Lock screen</ServerCommand>
            <ServerCommand>Sleep</ServerCommand>
            """.trimIndent(),
        )
        val commands = NvHTTP.getXmlArray(info, "ServerCommand", false)
        val permission = NvHTTP.getXmlString(info, "Permission", false)

        val evidence = NvHTTP.hostEvidence(info, permission, PairingManager.PairState.PAIRED, commands)

        assertTrue(evidence.paired)
        assertEquals("view | list, Apollo's default for a later device", (1L shl 25) or (1L shl 24), evidence.permission)
        assertEquals(true, evidence.virtualDisplayCapable)
        assertEquals(false, evidence.virtualDisplayDriverReady)
        assertEquals(2, evidence.serverCommandCount)
        assertEquals(NovaHostFeatureState.NEEDS_PERMISSION, evidence.state(NovaHostFeature.LAUNCH))
        assertEquals(NovaHostFeatureState.HOST_SETUP, evidence.state(NovaHostFeature.VIRTUAL_DISPLAY))
    }

    @Test
    fun aStockReplyWithoutTheFieldsReportsNothing() {
        val info = serverInfo("")
        val evidence = NvHTTP.hostEvidence(
            info,
            NvHTTP.getXmlString(info, "Permission", false),
            PairingManager.PairState.PAIRED,
            NvHTTP.getXmlArray(info, "ServerCommand", false),
        )

        assertNull(evidence.permission)
        assertNull(evidence.virtualDisplayCapable)
        assertNull(evidence.virtualDisplayDriverReady)
        assertEquals(0, evidence.serverCommandCount)
        assertEquals(NovaHostFeatureState.NOT_REPORTED, evidence.state(NovaHostFeature.LAUNCH))
        assertEquals(NovaHostFeatureState.NOT_REPORTED, evidence.state(NovaHostFeature.VIRTUAL_DISPLAY))
    }

    @Test
    fun anUnpairedReplyIsRecordedAsUnpaired() {
        val info = serverInfo("<Permission>117440512</Permission>")
        val evidence = NvHTTP.hostEvidence(info, "117440512", PairingManager.PairState.NOT_PAIRED, emptyList())

        assertFalse(evidence.paired)
        assertEquals(NovaHostFeatureState.PAIR_FIRST, evidence.state(NovaHostFeature.LAUNCH))
    }

    @Test
    fun evidenceTravelsWithAnUpdateAndAWholeCopy() {
        val polled = ComputerDetails().apply {
            uuid = "host-1"
            hostEvidence = NvHTTP.hostEvidence(serverInfo(""), "67108864", PairingManager.PairState.PAIRED, null)
        }
        val known = ComputerDetails().apply { uuid = "host-1" }
        known.update(polled)
        assertEquals(polled.hostEvidence, known.hostEvidence)
        assertEquals(polled.hostEvidence, ComputerDetails(polled).hostEvidence)

        // A later update without a poll's reply, such as one loaded from the database, carries none.
        known.update(ComputerDetails().apply { uuid = "host-1" })
        assertNull(known.hostEvidence)
    }

    @Test
    fun theDebugDumpNoLongerReadsListingAsViewingOrLaunching() {
        val listOnly = ComputerDetails().apply { permission = 1 shl 24 }.toString()
        assertTrue(listOnly.contains(" - List Apps: true"))
        assertTrue(listOnly.contains(" - View Streams: false"))
        assertTrue(listOnly.contains(" - Launch Apps: false"))

        val launchOnly = ComputerDetails().apply { permission = 1 shl 26 }.toString()
        assertTrue(launchOnly.contains(" - View Streams: true"))
        assertTrue(launchOnly.contains(" - Launch Apps: true"))
    }
}
