package com.papi.nova.hosts

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.papi.nova.nvstream.http.ComputerDetails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.cert.X509Certificate

/**
 * The per-host record of capabilities (#348): one host and pinned certificate per entry, a
 * paired online reply only, damage and other pairings discarded, and never fresh.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaHostCapabilityCacheTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: SharedPreferences
    private var now = 1_800_000_000_000L
    private lateinit var cache: NovaHostCapabilityCache

    private val certA = cert(byteArrayOf(1, 2, 3))
    private val certB = cert(byteArrayOf(9, 9, 9))
    private val launchAndView = (1L shl 26) or (1L shl 25)

    private fun cert(bytes: ByteArray): X509Certificate = mock(X509Certificate::class.java).also {
        `when`(it.encoded).thenReturn(bytes)
    }

    private fun evidence(permission: Long? = launchAndView, paired: Boolean = true) =
        NovaHostEvidence(paired, permission, virtualDisplayCapable = true, virtualDisplayDriverReady = true, serverCommandCount = 1)

    private fun host(
        uuid: String = "host-a",
        cert: X509Certificate? = certA,
        state: ComputerDetails.State = ComputerDetails.State.ONLINE,
        evidence: NovaHostEvidence? = evidence(),
    ) = ComputerDetails().apply {
        this.uuid = uuid
        this.serverCert = cert
        this.state = state
        this.hostEvidence = evidence
    }

    private fun offline(uuid: String = "host-a", cert: X509Certificate? = certA) =
        host(uuid, cert, ComputerDetails.State.OFFLINE, evidence = null)

    @Before
    fun setUp() {
        prefs = context.getSharedPreferences("host-capability-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        cache = NovaHostCapabilityCache(prefs) { now }
    }

    @Test
    fun anOfflineHostShowsWhatItLastReportedAsNotFresh() {
        cache.record(host())
        now += 60_000

        val recorded = cache.snapshotFor(offline())

        assertNotNull(recorded)
        assertFalse("a recorded reply is never this poll's", recorded!!.fresh)
        assertEquals(now - 60_000, recorded.observedAtMillis)
        assertEquals(evidence(), recorded.evidence)
    }

    @Test
    fun anOnlineHostWithAReplyIsAlwaysReadFromThatReply() {
        cache.record(host(evidence = evidence(permission = 0L)))
        val live = cache.snapshotFor(host(evidence = evidence(permission = launchAndView)))!!
        assertTrue(live.fresh)
        assertEquals(launchAndView, live.evidence.permission)
    }

    @Test
    fun entriesAreIsolatedPerHost() {
        cache.record(host(uuid = "host-a", evidence = evidence(permission = launchAndView)))
        cache.record(host(uuid = "host-b", cert = certB, evidence = evidence(permission = 1L shl 24)))

        assertEquals(launchAndView, cache.snapshotFor(offline("host-a"))!!.evidence.permission)
        assertEquals(1L shl 24, cache.snapshotFor(offline("host-b", certB))!!.evidence.permission)
        cache.forget("host-a")
        assertNull(cache.snapshotFor(offline("host-a")))
        assertNotNull("forgetting one host keeps the others", cache.snapshotFor(offline("host-b", certB)))
    }

    @Test
    fun anotherPinnedCertificateDiscardsTheEntry() {
        cache.record(host(cert = certA))
        assertNull("re-paired or another machine: the entry describes nothing", cache.snapshotFor(offline(cert = certB)))
        assertFalse("and it is removed", prefs.contains("host-a"))
    }

    @Test
    fun onlyAPairedOnlineReplyWithAPinnedCertificateIsRecorded() {
        cache.record(host(cert = null))
        assertFalse("no certificate, no pairing to scope it to", prefs.contains("host-a"))
        cache.record(host(state = ComputerDetails.State.OFFLINE))
        assertFalse(prefs.contains("host-a"))
        cache.record(host(evidence = null))
        assertFalse(prefs.contains("host-a"))
        cache.record(host(evidence = evidence(paired = false)))
        assertFalse(prefs.contains("host-a"))
        assertNull("without a pinned certificate nothing is read either", cache.snapshotFor(offline(cert = null)))
    }

    @Test
    fun aHostThatNoLongerPairsThisDeviceDropsItsEntry() {
        cache.record(host())
        assertTrue(prefs.contains("host-a"))
        cache.record(host(evidence = evidence(paired = false)))
        assertFalse(prefs.contains("host-a"))
    }

    @Test
    fun damagedOrForeignEntriesAreDiscarded() {
        val damaged = listOf(
            "not json",
            "{}",
            """{"v":2,"cert":"${"a".repeat(64)}","at":1,"evidence":{"paired":true,"commands":0}}""",
            """{"v":1,"cert":"short","at":1,"evidence":{"paired":true,"commands":0}}""",
            """{"v":1,"cert":"${"a".repeat(64)}","at":-5,"evidence":{"paired":true,"commands":0}}""",
            """{"v":1,"cert":"${"a".repeat(64)}","at":1,"evidence":{"paired":true,"commands":-3}}""",
            """{"v":1,"cert":"${"a".repeat(64)}","at":1}""",
        )
        for (raw in damaged) {
            prefs.edit().putString("host-a", raw).commit()
            assertNull(raw, cache.snapshotFor(offline()))
            assertFalse("$raw is removed", prefs.contains("host-a"))
        }
    }

    @Test
    fun anEntryDatedInTheFutureIsDiscarded() {
        cache.record(host())
        now -= NovaHostCapabilityCache.MAX_CLOCK_SKEW_MILLIS + 1
        assertNull(cache.snapshotFor(offline()))
        assertFalse(prefs.contains("host-a"))
    }

    @Test
    fun anUnpairedStoredEntryIsDiscarded() {
        val fingerprint = NovaHostCapabilityCache.fingerprint(certA)!!
        prefs.edit().putString(
            "host-a",
            """{"v":1,"cert":"$fingerprint","at":$now,"evidence":${evidence(paired = false).toJson()}}""",
        ).commit()
        assertNull(cache.snapshotFor(offline()))
        assertFalse(prefs.contains("host-a"))
    }

    @Test
    fun anUnchangedReplyIsRewrittenOnlyAfterTheRefreshInterval() {
        cache.record(host())
        val first = prefs.getString("host-a", null)
        now += 1_000
        cache.record(host())
        assertEquals("polls repeat the reply; nothing new is written", first, prefs.getString("host-a", null))

        now += NovaHostCapabilityCache.REFRESH_MILLIS
        cache.record(host())
        assertEquals(now, cache.snapshotFor(offline())!!.observedAtMillis)

        now += 1_000
        cache.record(host(evidence = evidence(permission = 1L shl 24)))
        assertEquals("a changed reply is written at once", 1L shl 24, cache.snapshotFor(offline())!!.evidence.permission)
    }

    @Test
    fun theEntryHoldsNoAddressMacOrName() {
        val details = host().apply {
            name = "Living Room PC"
            macAddress = "00:11:22:33:44:55"
            activeAddress = ComputerDetails.AddressTuple("192.168.1.20", 47989)
        }
        cache.record(details)
        val raw = prefs.getString("host-a", null)!!
        assertFalse(raw.contains("Living Room"))
        assertFalse(raw.contains("00:11:22"))
        assertFalse(raw.contains("192.168"))
    }
}
