package com.papi.nova.launcherexport

import com.papi.nova.launcherexport.NovaLauncherArtContentPolicy.Facts
import com.papi.nova.launcherexport.NovaLauncherArtContentPolicy.Read
import com.papi.nova.launcherexport.NovaLauncherArtContentPolicy.Refusal
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The trampoline reads a launcher's `content://` entry only with a real grant from a provider that
 * is not Nova's, and only a bounded, well-formed entry.
 */
class NovaLauncherArtContentPolicyTest {
    private val own = "com.papi.nova.pre"
    private val ownAuthorities = setOf("$own.fileprovider", "poster.$own", "$own.androidx-startup")
    private val esDe = Facts(
        scheme = "content",
        authority = "org.es_de.frontend.fileprovider",
        path = "/root/storage/emulated/0/ROMs/nova/Portal.art",
        providerPackage = "org.es_de.frontend",
        granted = true,
    )

    private fun check(facts: Facts) = NovaLauncherArtContentPolicy.check(facts, own, ownAuthorities)

    @Test
    fun aGrantedEntryFromALauncherIsRead() {
        assertNull(check(esDe))
        val saf = esDe.copy(
            authority = "com.android.externalstorage.documents",
            path = "/tree/primary:ROMs/document/primary:ROMs/nova/Portal.ART",
            providerPackage = "com.android.externalstorage",
        )
        assertNull(check(saf))
        val opaque = esDe.copy(path = "/item/1234", displayName = "Portal.art")
        assertNull("a provider with opaque paths names the file in its display name", check(opaque))
    }

    @Test
    fun anUngrantedUriIsRefusedEvenFromAnOpenProvider() {
        assertEquals(Refusal.NOT_GRANTED, check(esDe.copy(granted = false)))
    }

    @Test
    fun anUngrantedUriFromAProviderNovaCannotSeeSaysItWasNotGranted() {
        // Android hides another app's provider from Nova until that app grants Nova access.
        assertEquals(Refusal.NOT_GRANTED, check(esDe.copy(providerPackage = null, granted = false)))
        assertEquals(
            "Nova's own providers are still refused as Nova's, granted or not",
            Refusal.OWN_PROVIDER,
            check(esDe.copy(authority = "$own.fileprovider", providerPackage = null, granted = false)),
        )
        assertEquals(Refusal.OWN_PROVIDER, check(esDe.copy(authority = "innocent.looking", providerPackage = own, granted = false)))
        assertEquals(Refusal.BAD_AUTHORITY, check(esDe.copy(authority = "0@org.es_de.frontend.fileprovider", granted = false)))
        assertEquals(Refusal.NOT_CONTENT, check(esDe.copy(scheme = "file", granted = false)))
        assertEquals("a granted URI still has to resolve", Refusal.UNRESOLVED_PROVIDER, check(esDe.copy(providerPackage = null)))
    }

    @Test
    fun novasOwnProvidersAreRefusedByNameAndByWhatTheyResolveTo() {
        for (authority in ownAuthorities) {
            assertEquals(authority, Refusal.OWN_PROVIDER, check(esDe.copy(authority = authority, providerPackage = own)))
        }
        assertEquals(
            "an alias authority that resolves to Nova",
            Refusal.OWN_PROVIDER,
            check(esDe.copy(authority = "innocent.looking", providerPackage = own)),
        )
    }

    @Test
    fun anAuthorityThatIsNotPlainOrResolvesToNothingIsRefused() {
        assertEquals(Refusal.BAD_AUTHORITY, check(esDe.copy(authority = "0@$own.fileprovider")))
        assertEquals(Refusal.BAD_AUTHORITY, check(esDe.copy(authority = "")))
        assertEquals(Refusal.BAD_AUTHORITY, check(esDe.copy(authority = null)))
        assertEquals(Refusal.BAD_AUTHORITY, check(esDe.copy(authority = "host:8080")))
        assertEquals(Refusal.UNRESOLVED_PROVIDER, check(esDe.copy(providerPackage = null)))
    }

    @Test
    fun onlyContentUrisNamingAnEntryAreTakenThisWay() {
        assertEquals(Refusal.NOT_CONTENT, check(esDe.copy(scheme = "file")))
        assertEquals(Refusal.NOT_CONTENT, check(esDe.copy(scheme = null)))
        assertEquals(Refusal.NOT_ART, check(esDe.copy(path = "/root/sdcard/notes.txt")))
        assertEquals(Refusal.NOT_ART, check(esDe.copy(path = "/item/1", displayName = "notes.txt")))
    }

    @Test
    fun readsAreBoundedAndStopWhenCancelledOrBroken() {
        val max = NovaLauncherEntry.MAX_BYTES
        assertArrayEquals(ByteArray(max) { 'a'.code.toByte() }, NovaLauncherArtContentPolicy.readBounded(ByteArrayInputStream(ByteArray(max) { 'a'.code.toByte() }), max))
        assertNull(NovaLauncherArtContentPolicy.readBounded(ByteArrayInputStream(ByteArray(max + 1)), max))

        val endless = object : InputStream() {
            override fun read(): Int = 'a'.code
        }
        assertNull("a stream that never ends stops at the bound", NovaLauncherArtContentPolicy.readBounded(endless, max))

        val broken = object : InputStream() {
            var calls = 0
            override fun read(): Int = throw IOException("provider died")
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                if (calls++ == 0) { b[off] = '['.code.toByte(); 1 } else throw IOException("provider died")
        }
        try {
            NovaLauncherArtContentPolicy.readBounded(broken, max)
            fail("a failed read is not a short entry")
        } catch (expected: IOException) {
        }

        var reads = 0
        try {
            NovaLauncherArtContentPolicy.readBounded(endless, max) { if (++reads > 2) throw CancellationException("left") }
            fail("a cancelled read stops")
        } catch (expected: CancellationException) {
            assertEquals(3, reads)
        }
    }

    @Test
    fun onlyAWholeWellFormedEntryIsTaken() {
        val host = "11111111-2222-3333-4444-555555555555"
        val good = "[host_uuid] $host\n[app_id] 5\n".toByteArray()
        assertTrue(NovaLauncherArtContentPolicy.parse(good) is Read.Entry)
        assertEquals(Read.Refused(Refusal.TOO_LARGE), NovaLauncherArtContentPolicy.parse(null))
        assertEquals(Read.Refused(Refusal.NOT_AN_ENTRY), NovaLauncherArtContentPolicy.parse(byteArrayOf(0xC3.toByte(), 0x28)))
        assertEquals("truncated mid-line", Read.Refused(Refusal.NOT_AN_ENTRY), NovaLauncherArtContentPolicy.parse("[host_uuid] $host\n[app_".toByteArray()))
        assertEquals(Read.Refused(Refusal.NOT_AN_ENTRY), NovaLauncherArtContentPolicy.parse(ByteArray(0)))
        assertEquals(Read.Refused(Refusal.NOT_AN_ENTRY), NovaLauncherArtContentPolicy.parse("PK\u0003\u0004zip".toByteArray()))
    }
}
