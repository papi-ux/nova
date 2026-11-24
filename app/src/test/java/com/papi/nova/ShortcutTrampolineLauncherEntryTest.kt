package com.papi.nova

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ComponentName
import com.papi.nova.computers.ComputerManagerService
import org.mockito.Mockito.mock
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.papi.nova.launcherexport.NovaLauncherArtContentRead
import com.papi.nova.launcherexport.NovaLauncherArtContentReader
import com.papi.nova.launcherexport.NovaLauncherEntry
import com.papi.nova.launcherexport.NovaLauncherGame
import com.papi.nova.launcherexport.NovaLauncherReadCancellation
import com.papi.nova.ui.panel.NovaStatePage
import com.papi.nova.ui.panel.NovaSurfaces
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * A launcher hands the trampoline an entry as a `content://` URI. It is read only with a real
 * read grant from a provider that is not Nova's, off the main thread, bounded, and strictly; then
 * the host and app go through the same checks as a shortcut's extras. The platform's answers are
 * stood in for, because Robolectric keeps no URI grants.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, shadows = [com.papi.nova.shadows.ShadowMoonBridge::class])
class ShortcutTrampolineLauncherEntryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val host = "11111111-2222-3333-4444-555555555555"
    private val app = "aaaaaaaa-0000-0000-0000-000000000001"
    private val entry = NovaLauncherEntry.serialize(host, "Gaming PC", NovaLauncherGame(app, 7, "Portal"))
    private val uri = Uri.parse("content://org.es_de.frontend.fileprovider/root/storage/emulated/0/ROMs/nova/Portal.art")
    private var controller: ActivityController<ShortcutTrampoline>? = null

    private inner class Platform(
        var provider: String? = "org.es_de.frontend",
        var granted: Boolean = true,
        var bytes: () -> InputStream? = { ByteArrayInputStream(entry.toByteArray()) },
        var name: (NovaLauncherReadCancellation) -> String? = { null },
    ) : NovaLauncherArtContentReader.Access {
        var opened = 0
        override val ownPackage: String = context.packageName
        override val ownAuthorities: Set<String> = setOf("${context.packageName}.fileprovider")
        override fun providerPackage(authority: String): String? = provider
        override fun hasReadGrant(uri: Uri): Boolean = granted
        override fun displayName(uri: Uri, cancellation: NovaLauncherReadCancellation): String? = name(cancellation)
        override fun open(uri: Uri, cancellation: NovaLauncherReadCancellation): InputStream? {
            opened++
            return bytes()
        }
    }

    @Before
    fun quiet() {
        TestLogSuppressor.install()
        Shadows.shadowOf(context as Application).setComponentNameAndServiceForBindService(
            ComponentName(context, ComputerManagerService::class.java),
            mock(ComputerManagerService.ComputerManagerBinder::class.java),
        )
    }

    @After
    fun reset() {
        NovaLauncherArtContentReader.installForTest(null)
        controller?.let { runCatching { it.destroy() } }
    }

    private fun open(platform: Platform, data: Uri = uri): ShortcutTrampoline {
        NovaLauncherArtContentReader.installForTest { platform }
        val intent = Intent(Intent.ACTION_VIEW, data, context, ShortcutTrampoline::class.java)
        return Robolectric.buildActivity(ShortcutTrampoline::class.java, intent).also { controller = it }.create().get()
    }

    /** Lets the read finish on its own thread and its answer land on the main thread. */
    private fun settle(activity: ShortcutTrampoline, until: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (until()) return
            Thread.sleep(10)
        }
    }

    private fun problem(activity: ShortcutTrampoline): NovaStatePage.Problem? =
        NovaSurfaces.of(activity).states.value.lastOrNull() as? NovaStatePage.Problem

    private fun launchedHost(activity: ShortcutTrampoline): String? = activity.intent.getStringExtra(AppView.UUID_EXTRA)

    @Test
    fun aGrantedEntryFromALauncherNamesItsHostForTheUsualChecks() {
        val activity = open(Platform())
        settle(activity) { launchedHost(activity) != null || problem(activity) != null }
        assertEquals(host, launchedHost(activity))
        assertNull(problem(activity)?.message?.takeIf { it.contains(".art") })
    }

    @Test
    fun anUngrantedEntryIsNeverOpened() {
        val platform = Platform(granted = false)
        val activity = open(platform)
        settle(activity) { problem(activity) != null }
        assertEquals(context.getString(R.string.nova_launcher_art_not_granted), problem(activity)?.message)
        assertEquals(0, platform.opened)
        assertNull(launchedHost(activity))
    }

    @Test
    fun novasOwnProviderIsNeverReadEvenUnderAnotherName() {
        for (platform in listOf(
            Platform(provider = context.packageName),
            Platform(provider = null),
        )) {
            val activity = open(platform)
            settle(activity) { problem(activity) != null }
            assertEquals(context.getString(R.string.hosts_art_invalid_uri), problem(activity)?.message)
            assertEquals(0, platform.opened)
            controller?.destroy()
            controller = null
        }
        val own = Platform()
        val activity = open(own, Uri.parse("content://${context.packageName}.fileprovider/cache/Portal.art"))
        settle(activity) { problem(activity) != null }
        assertEquals(0, own.opened)
    }

    @Test
    fun oversizedTruncatedOrBrokenEntriesAreRefused() {
        val cases = mapOf<String, () -> InputStream?>(
            "oversized" to { ByteArrayInputStream(ByteArray(NovaLauncherEntry.MAX_BYTES + 1) { 'a'.code.toByte() }) },
            "truncated" to { ByteArrayInputStream("[host_uuid] $host\n[app_".toByteArray()) },
            "not text" to { ByteArrayInputStream(byteArrayOf(0xC3.toByte(), 0x28)) },
        )
        for ((name, bytes) in cases) {
            val activity = open(Platform(bytes = bytes))
            settle(activity) { problem(activity) != null }
            assertEquals(name, context.getString(R.string.nova_launcher_art_not_entry), problem(activity)?.message)
            assertNull(name, launchedHost(activity))
            controller?.destroy()
            controller = null
        }
        val failing = open(Platform(bytes = { throw IOException("provider died") }))
        settle(failing) { problem(failing) != null }
        assertEquals(context.getString(R.string.nova_launcher_art_unreadable), problem(failing)?.message)
    }

    @Test
    fun leavingDuringABlockedReadClosesTheEntryAtOnceAndShowsNothing() {
        // A stalled provider: the read returns only when the entry is closed, which this test
        // never does itself. Only leaving the trampoline may close it.
        val reading = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val released = CountDownLatch(1)
        val stalled = object : InputStream() {
            @Volatile var closed = false
            override fun read(): Int = throw IOException("bulk reads only")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                try {
                    reading.countDown()
                    closedLatch.await(30, TimeUnit.SECONDS)
                    throw IOException("closed while reading")
                } finally {
                    released.countDown()
                }
            }
            override fun close() {
                closed = true
                closedLatch.countDown()
            }
        }
        val activity = open(Platform(bytes = { stalled }))
        assertTrue(reading.await(5, TimeUnit.SECONDS))

        controller?.destroy()
        controller = null
        assertTrue("destroying the trampoline closes the entry before destroy() returns", stalled.closed)
        assertTrue("and lets the provider's thread go", released.await(5, TimeUnit.SECONDS))

        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull("no dialog after the trampoline is gone", problem(activity))
        assertNull(launchedHost(activity))
    }

    @Test
    fun aProviderRefusingAtRunTimeIsADialogNotACrash() {
        val refusals = listOf<() -> InputStream?>(
            { throw IllegalArgumentException("Unknown URI") },
            { throw IllegalStateException("provider is gone") },
            { throw NullPointerException("provider bug") },
        )
        for (refuse in refusals) {
            val activity = open(Platform(bytes = refuse))
            settle(activity) { problem(activity) != null }
            assertEquals(context.getString(R.string.nova_launcher_art_unreadable), problem(activity)?.message)
            assertNull(launchedHost(activity))
            controller?.destroy()
            controller = null
        }
    }

    @Test
    fun anUngrantedEntryFromAProviderNovaCannotSeeSaysItWasNotGranted() {
        // Android hides another app's provider from Nova until that app grants Nova access.
        val hidden = Platform(provider = null, granted = false)
        val activity = open(hidden)
        settle(activity) { problem(activity) != null }
        assertEquals(context.getString(R.string.nova_launcher_art_not_granted), problem(activity)?.message)
        assertEquals(0, hidden.opened)
        assertNull(launchedHost(activity))
    }

    @Test
    fun theReaderHoldsTheApplicationNotTheTrampoline() {
        var given: Context? = null
        NovaLauncherArtContentReader.installForTest { given = it; Platform() }
        val intent = Intent(Intent.ACTION_VIEW, uri, context, ShortcutTrampoline::class.java)
        val activity = Robolectric.buildActivity(ShortcutTrampoline::class.java, intent).also { controller = it }.create().get()
        assertSame(activity.application, given)
        assertFalse(given is Activity)
    }

    /** A provider's entry that answers only when it is closed. */
    private class Stall : InputStream() {
        val reading = CountDownLatch(1)
        val released = CountDownLatch(1)
        private val closed = CountDownLatch(1)
        override fun read(): Int = throw IOException("bulk reads only")
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            try {
                reading.countDown()
                closed.await(30, TimeUnit.SECONDS)
                throw IOException("closed while reading")
            } finally {
                released.countDown()
            }
        }
        override fun close() = closed.countDown()
    }

    @Test
    fun anEntryIsRefusedWhileEveryReadThreadWaitsOnAProviderThatDoesNotAnswer() {
        awaitIdleReaders()
        val stalls = List(NovaLauncherArtContentRead.MAX_READS) { Stall() }
        val stuck = stalls.map { stall ->
            NovaLauncherArtContentReader.installForTest { Platform(bytes = { stall }) }
            Robolectric.buildActivity(ShortcutTrampoline::class.java, Intent(Intent.ACTION_VIEW, uri, context, ShortcutTrampoline::class.java)).create()
        }
        try {
            stalls.forEach { assertTrue(it.reading.await(5, TimeUnit.SECONDS)) }
            val healthy = Platform()
            val activity = open(healthy)
            settle(activity) { problem(activity) != null || launchedHost(activity) != null }
            assertEquals(context.getString(R.string.nova_launcher_art_unreadable), problem(activity)?.message)
            assertEquals("no provider is asked without a thread to ask it on", 0, healthy.opened)
            assertNull(launchedHost(activity))
        } finally {
            stuck.forEach { runCatching { it.destroy() } }
            stalls.forEach { it.released.await(5, TimeUnit.SECONDS) }
            awaitIdleReaders()
        }
    }

    /** A provider's cursor: reading it, and closing it, both wait until the provider answers. */
    private class StalledCursor : Closeable {
        val reading = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val closedBy = ConcurrentLinkedQueue<Thread>()

        fun firstName(): String {
            reading.countDown()
            answer.await(30, TimeUnit.SECONDS)
            return "Portal.art"
        }

        override fun close() {
            closedBy += Thread.currentThread()
            answer.await(30, TimeUnit.SECONDS)
            closed.countDown()
        }
    }

    @Test
    fun leavingDuringAStalledNameQueryNeverClosesTheProvidersCursorOnTheMainThread() {
        val cursor = StalledCursor()
        val platform = Platform(name = { cancellation ->
            // As the Android adapter queries a display name.
            NovaLauncherArtContentRead.queried(cancellation, cancel = {}, query = { cursor }) { it.firstName() }
        })
        val activity = open(platform, Uri.parse("content://org.es_de.frontend.fileprovider/item/42"))
        try {
            assertTrue(cursor.reading.await(5, TimeUnit.SECONDS))

            val main = Thread.currentThread()
            val started = System.nanoTime()
            controller?.destroy()
            controller = null
            val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("leaving does not wait for the provider: destroy took $tookMs ms", tookMs < 1_000)
            assertTrue("the main thread does not close the cursor", cursor.closedBy.none { it === main })
        } finally {
            cursor.answer.countDown()
        }
        assertTrue("the read closes its cursor itself", cursor.closed.await(5, TimeUnit.SECONDS))
        assertEquals(1, cursor.closedBy.size)
        assertEquals(0, platform.opened)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull(launchedHost(activity))
        awaitIdleReaders()
    }

    /** Lets the shared read threads finish what a test left them, so the next test has them all. */
    private fun awaitIdleReaders() {
        val readers = NovaLauncherArtContentRead.readExecutor as ThreadPoolExecutor
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (readers.activeCount > 0 && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(0, readers.activeCount)
    }
}
