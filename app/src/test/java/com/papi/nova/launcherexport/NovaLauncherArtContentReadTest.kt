package com.papi.nova.launcherexport

import com.papi.nova.launcherexport.NovaLauncherArtContentPolicy.Facts
import com.papi.nova.launcherexport.NovaLauncherArtContentPolicy.Read
import com.papi.nova.launcherexport.NovaLauncherArtContentPolicy.Refusal
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The trampoline's read of a launcher's entry: cancelled the moment its caller leaves, not at the
 * next read, with what it opened closed; a provider that refuses at run time is a refusal, not a
 * crash; and the grant, provider and size defenses are those of [NovaLauncherArtContentPolicy].
 */
class NovaLauncherArtContentReadTest {
    private val host = "11111111-2222-3333-4444-555555555555"
    private val app = "aaaaaaaa-0000-0000-0000-000000000001"
    private val entry = NovaLauncherEntry.serialize(host, "Gaming PC", NovaLauncherGame(app, 7, "Portal")).toByteArray()
    private val own = "com.papi.nova.pre"
    private val ownAuthorities = setOf("$own.fileprovider", "poster.$own")
    private val esDe = Facts(
        scheme = "content",
        authority = "org.es_de.frontend.fileprovider",
        path = "/root/storage/emulated/0/ROMs/nova/Portal.art",
        providerPackage = "org.es_de.frontend",
        granted = true,
    )
    private val worker: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "launcher-entry-test").apply { isDaemon = true }
    }
    private val providerCalls = AtomicInteger()

    @After
    fun stop() {
        worker.shutdownNow()
    }

    private suspend fun read(
        facts: Facts = esDe,
        displayName: (NovaLauncherReadCancellation) -> String? = { providerCalls.incrementAndGet(); null },
        open: (NovaLauncherReadCancellation) -> InputStream?,
    ): Read = NovaLauncherArtContentRead.read(facts, own, ownAuthorities, worker, displayName) {
        providerCalls.incrementAndGet()
        open(it)
    }

    /** A provider's pipe: a read waits until someone closes it, as a stalled provider's would. */
    private class BlockingInput : InputStream() {
        val reading = CountDownLatch(1)
        val released = CountDownLatch(1)
        private val closedLatch = CountDownLatch(1)
        val closed = AtomicBoolean(false)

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
            closed.set(true)
            closedLatch.countDown()
        }
    }

    @Test
    fun aGrantedWellFormedEntryIsRead() = runBlocking {
        val result = read { ByteArrayInputStream(entry) }
        assertEquals(host, (result as Read.Entry).values[NovaLauncherEntry.KEY_HOST_UUID])
    }

    @Test
    fun aReadBlockedOnTheProviderIsClosedByTheCancelItself() {
        val input = BlockingInput()
        var result: Read? = null
        runBlocking {
            val caller = launch(Dispatchers.Default) { result = read { input } }
            assertTrue(input.reading.await(5, TimeUnit.SECONDS))
            assertFalse(input.closed.get())

            caller.cancel()
            // Not at the next read, and not after the read returns: by the time cancel() returns.
            assertTrue("the entry is closed by the cancel", input.closed.get())

            caller.join()
            assertTrue(caller.isCancelled)
        }
        assertTrue("the provider's thread is let go", input.released.await(5, TimeUnit.SECONDS))
        assertNull("nothing is returned after the caller left", result)
    }

    @Test
    fun anOpenInFlightIsCancelledThroughItsSignal() {
        val started = CountDownLatch(1)
        val signalled = AtomicBoolean(false)
        runBlocking {
            val caller = launch(Dispatchers.Default) {
                read { cancellation ->
                    val signal = CountDownLatch(1)
                    cancellation.onCancel { signalled.set(true); signal.countDown() }
                    started.countDown()
                    signal.await(30, TimeUnit.SECONDS)
                    // What a provider honouring CancellationSignal throws: OperationCanceledException.
                    throw IllegalStateException("operation canceled")
                }
                fail("a cancelled read returns nothing")
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            caller.cancel()
            assertTrue("the platform signal is cancelled by the cancel", signalled.get())
            caller.join()
            assertTrue(caller.isCancelled)
        }
    }

    @Test
    fun anEntryOpenedAfterTheCallerLeftIsClosedUnread() {
        val opening = CountDownLatch(1)
        val provide = CountDownLatch(1)
        val reads = AtomicInteger()
        val closed = CountDownLatch(1)
        val late = object : InputStream() {
            override fun read(): Int = reads.incrementAndGet().let { -1 }
            override fun read(b: ByteArray, off: Int, len: Int): Int = reads.incrementAndGet().let { -1 }
            override fun close() = closed.countDown()
        }
        runBlocking {
            val caller = launch(Dispatchers.Default) {
                // A provider that ignores the signal and answers late.
                read { opening.countDown(); provide.await(30, TimeUnit.SECONDS); late }
            }
            assertTrue(opening.await(5, TimeUnit.SECONDS))
            caller.cancel()
            caller.join()
            assertTrue(caller.isCancelled)
        }
        provide.countDown()
        assertTrue("the late entry is closed as it arrives", closed.await(5, TimeUnit.SECONDS))
        assertEquals("and never read", 0, reads.get())
    }

    @Test
    fun aCallerAlreadyGoneAsksTheProviderNothing() {
        try {
            runBlocking {
                coroutineContext.job.cancel()
                read { ByteArrayInputStream(entry) }
            }
            fail("a cancelled caller gets its cancellation")
        } catch (expected: CancellationException) {
        }
        assertEquals(0, providerCalls.get())
    }

    @Test
    fun aProviderRefusingAtRunTimeIsARefusalNotACrash() = runBlocking {
        val refusals = listOf<() -> Nothing>(
            { throw IllegalArgumentException("Unknown URI") },
            { throw IllegalStateException("provider is gone") },
            { throw UnsupportedOperationException("no files here") },
            { throw NullPointerException("provider bug") },
            { throw IOException("pipe broke") },
        )
        for (refuse in refusals) {
            assertEquals(Read.Refused(Refusal.UNREADABLE), read { refuse() })
        }
        assertEquals(Read.Refused(Refusal.NOT_GRANTED), read { throw SecurityException("grant revoked") })
        assertEquals(Read.Refused(Refusal.UNREADABLE), read { null })

        val failsMidway = object : InputStream() {
            var calls = 0
            override fun read(): Int = throw IOException("bulk reads only")
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                if (calls++ == 0) { b[off] = '['.code.toByte(); 1 } else throw IllegalStateException("cursor window closed")
        }
        assertEquals(Read.Refused(Refusal.UNREADABLE), read { failsMidway })
    }

    @Test
    fun aProviderThatWillNotNameAnOpaqueFileHasNotNamedAnEntry() = runBlocking {
        val opaque = esDe.copy(path = "/item/42")
        providerCalls.set(0)
        val result = read(opaque, displayName = { throw IllegalArgumentException("no such column") }) {
            fail("never opened")
            null
        }
        assertEquals(Read.Refused(Refusal.NOT_ART), result)
        assertEquals(0, providerCalls.get())
        assertTrue(read(opaque, displayName = { "Portal.art" }) { ByteArrayInputStream(entry) } is Read.Entry)
    }

    @Test
    fun aCancellationIsAlwaysRethrownNeverRefused() {
        try {
            runBlocking { read { throw CancellationException("the provider's own") } }
            fail("rethrown")
        } catch (expected: CancellationException) {
        }
    }

    @Test
    fun theGrantProviderAndSizeDefensesAreUnchanged() = runBlocking {
        providerCalls.set(0)
        assertEquals(Read.Refused(Refusal.NOT_GRANTED), read(esDe.copy(granted = false)) { ByteArrayInputStream(entry) })
        assertEquals(Read.Refused(Refusal.OWN_PROVIDER), read(esDe.copy(providerPackage = own)) { ByteArrayInputStream(entry) })
        assertEquals(
            Read.Refused(Refusal.OWN_PROVIDER),
            read(esDe.copy(authority = "$own.fileprovider", providerPackage = own)) { ByteArrayInputStream(entry) },
        )
        assertEquals(Read.Refused(Refusal.UNRESOLVED_PROVIDER), read(esDe.copy(providerPackage = null)) { ByteArrayInputStream(entry) })
        assertEquals(Read.Refused(Refusal.BAD_AUTHORITY), read(esDe.copy(authority = "0@$own.fileprovider")) { ByteArrayInputStream(entry) })
        assertEquals("refused before the provider is asked anything", 0, providerCalls.get())

        assertEquals(
            Read.Refused(Refusal.TOO_LARGE),
            read { ByteArrayInputStream(ByteArray(NovaLauncherEntry.MAX_BYTES + 1) { 'a'.code.toByte() }) },
        )
        assertEquals(Read.Refused(Refusal.NOT_AN_ENTRY), read { ByteArrayInputStream(byteArrayOf(0xC3.toByte(), 0x28)) })
        assertEquals(Read.Refused(Refusal.NOT_AN_ENTRY), read { ByteArrayInputStream("[host_uuid] $host\n[app_".toByteArray()) })
    }

    @Test
    fun noThreadToReadOnIsARefusal() = runBlocking {
        worker.shutdownNow()
        assertEquals(Read.Refused(Refusal.UNREADABLE), read { ByteArrayInputStream(entry) })
    }

    @Test
    fun theCancellationRunsWhatWasRegisteredOnceAndLateRegistrationsAtOnce() {
        val cancellation = NovaLauncherReadCancellation()
        val runs = AtomicInteger()
        cancellation.onCancel { runs.incrementAndGet() }
        cancellation.onCancel { throw IllegalStateException("already closed") }
        cancellation.cancel()
        cancellation.cancel()
        assertEquals(1, runs.get())
        cancellation.onCancel { runs.incrementAndGet() }
        assertEquals(2, runs.get())
        try {
            cancellation.throwIfCancelled()
            fail("cancelled")
        } catch (expected: CancellationException) {
        }
    }

    /**
     * A provider's cursor. Reading it waits for the provider, and so does closing it: the provider
     * serves both under one lock, so a close while a read is stuck waits as long as the read.
     */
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
    fun leavingNeverClosesTheProvidersCursorOnTheThreadThatLeaves() {
        val cursor = StalledCursor()
        val signalled = AtomicBoolean(false)
        var result: Read? = null
        runBlocking {
            val caller = launch(Dispatchers.Default) {
                result = read(
                    esDe.copy(path = "/item/42"),
                    displayName = { cancellation ->
                        NovaLauncherArtContentRead.queried(cancellation, cancel = { signalled.set(true) }, query = { cursor }) {
                            it.firstName()
                        }
                    },
                ) { ByteArrayInputStream(entry) }
            }
            assertTrue(cursor.reading.await(5, TimeUnit.SECONDS))

            val leaving = Thread.currentThread()
            val started = System.nanoTime()
            caller.cancel()
            val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("the query is cancelled through its signal", signalled.get())
            assertTrue("the thread that leaves does not close the cursor", cursor.closedBy.none { it === leaving })
            assertTrue("nor waits for the provider: cancel took $tookMs ms", tookMs < 1_000)
            caller.join()
            assertTrue(caller.isCancelled)
        }
        cursor.answer.countDown()
        assertTrue("the read closes its cursor itself once the provider answers", cursor.closed.await(5, TimeUnit.SECONDS))
        assertEquals(1, cursor.closedBy.size)
        assertNull("nothing is returned after the caller left", result)
    }

    @Test
    fun aCursorArrivingAfterTheCancelIsClosedUnreadByTheRead() {
        val cancellation = NovaLauncherReadCancellation()
        cancellation.cancel()
        val closedBy = ConcurrentLinkedQueue<Thread>()
        val late = Closeable { closedBy += Thread.currentThread() }
        try {
            NovaLauncherArtContentRead.queried(cancellation, cancel = {}, query = { late }) { fail("never read"); null }
            fail("cancelled")
        } catch (expected: CancellationException) {
        }
        assertEquals(listOf(Thread.currentThread()), closedBy.toList())
    }

    @Test
    fun anEntryTheReadIsClosingIsNotClosedAgainByTheCancel() {
        val closing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val closes = AtomicInteger()
        val input = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int = -1
            override fun close() {
                if (closes.incrementAndGet() == 1) {
                    closing.countDown()
                    finish.await(5, TimeUnit.SECONDS)
                }
            }
        }
        runBlocking {
            val caller = launch(Dispatchers.Default) { read { input } }
            assertTrue("the read is closing its entry", closing.await(5, TimeUnit.SECONDS))
            val started = System.nanoTime()
            caller.cancel()
            assertTrue("the cancel does not wait for that close", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1_000)
            assertEquals("nor closes the entry a second time", 1, closes.get())
            finish.countDown()
            caller.join()
        }
        worker.shutdown()
        assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(1, closes.get())
    }

    /**
     * A provider's descriptor and the streams made from it: closing either closes the descriptor,
     * and [closes] counts every close that reaches it.
     */
    private class Descriptor(private val bytes: ByteArray) : Closeable {
        val closes = AtomicInteger()
        val closed = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val reads = AtomicInteger()

        override fun close() {
            closes.incrementAndGet()
            closed.countDown()
        }

        /** A stream over this descriptor; [stall] makes a read wait until the descriptor is closed. */
        fun stream(stall: Boolean = false): InputStream = object : InputStream() {
            private val data = ByteArrayInputStream(bytes)
            override fun read(): Int = throw IOException("bulk reads only")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads.incrementAndGet()
                reading.countDown()
                if (stall) {
                    closed.await(30, TimeUnit.SECONDS)
                    throw IOException("closed while reading")
                }
                return data.read(b, off, len)
            }
            override fun close() = this@Descriptor.close()
        }
    }

    @Test
    fun whatTheReadHoldsIsClosedOnceWhoeverClosesItAndNeverAfterItIsHandedOn() {
        val racers = Executors.newFixedThreadPool(2)
        try {
            repeat(2_000) { round ->
                val closes = AtomicInteger()
                val cancellation = NovaLauncherReadCancellation()
                val held = cancellation.hold(Closeable { closes.incrementAndGet() })
                val start = CyclicBarrier(2)
                if (round % 2 == 0) {
                    // The read closing it as the cancel does.
                    listOf(racers.submit { start.await(); held.close() }, racers.submit { start.await(); cancellation.cancel() })
                        .forEach { it.get(5, TimeUnit.SECONDS) }
                    assertEquals("round $round", 1, closes.get())
                } else {
                    // The read handing it on as the cancel closes it.
                    val handedOn = racers.submit<Boolean> { start.await(); held.release() }
                    racers.submit { start.await(); cancellation.cancel() }.get(5, TimeUnit.SECONDS)
                    assertEquals("round $round", if (handedOn.get(5, TimeUnit.SECONDS)) 0 else 1, closes.get())
                }
            }
        } finally {
            racers.shutdownNow()
        }
    }

    private fun opening(open: () -> Descriptor?, stream: (Descriptor) -> InputStream): (NovaLauncherReadCancellation) -> InputStream? =
        { cancellation -> NovaLauncherArtContentRead.opened(cancellation, cancel = {}, open = open, stream = stream) }

    private fun awaitIdleWorker() {
        worker.shutdown()
        assertTrue("the provider's thread finishes", worker.awaitTermination(5, TimeUnit.SECONDS))
    }

    @Test
    fun aReadDescriptorIsClosedOnce() {
        val descriptor = Descriptor(entry)
        val result = runBlocking { read(open = opening({ descriptor }) { it.stream() }) }
        assertTrue(result is Read.Entry)
        assertEquals(1, descriptor.closes.get())
    }

    @Test
    fun aCancelDuringABlockedReadClosesTheDescriptorOnceAndAtOnce() {
        val descriptor = Descriptor(entry)
        runBlocking {
            val caller = launch(Dispatchers.Default) { read(open = opening({ descriptor }) { it.stream(stall = true) }) }
            assertTrue(descriptor.reading.await(5, TimeUnit.SECONDS))
            caller.cancel()
            assertEquals("closed by the cancel itself", 1, descriptor.closes.get())
            caller.join()
        }
        awaitIdleWorker()
        assertEquals("and by nothing else afterwards", 1, descriptor.closes.get())
    }

    @Test
    fun aCancelWhileTheStreamIsMadeClosesTheDescriptorOnceAndReadsNothing() {
        val descriptor = Descriptor(entry)
        val making = CountDownLatch(1)
        runBlocking {
            val caller = launch(Dispatchers.Default) {
                read(open = opening({ descriptor }) {
                    // A stream that reaches its start offset only when the descriptor answers.
                    making.countDown()
                    it.closed.await(30, TimeUnit.SECONDS)
                    it.stream()
                })
            }
            assertTrue(making.await(5, TimeUnit.SECONDS))
            caller.cancel()
            assertEquals("the descriptor is closed by the cancel itself", 1, descriptor.closes.get())
            caller.join()
            assertTrue(caller.isCancelled)
        }
        awaitIdleWorker()
        assertEquals("its stream is not closed again", 1, descriptor.closes.get())
        assertEquals(0, descriptor.reads.get())
    }

    @Test
    fun aStreamThatCannotBeMadeLeavesItsDescriptorClosedOnce() {
        for (failure in listOf(IOException("cannot reach the start offset"), IllegalStateException("descriptor gone"))) {
            val descriptor = Descriptor(entry)
            val result = runBlocking { read(open = opening({ descriptor }) { throw failure }) }
            assertEquals(failure.toString(), Read.Refused(Refusal.UNREADABLE), result)
            assertEquals(failure.toString(), 1, descriptor.closes.get())
        }
    }

    @Test
    fun aDescriptorArrivingAfterTheCancelIsClosedOnceUnread() {
        val descriptor = Descriptor(entry)
        val opening = CountDownLatch(1)
        val provide = CountDownLatch(1)
        runBlocking {
            val caller = launch(Dispatchers.Default) {
                read(open = opening({ opening.countDown(); provide.await(30, TimeUnit.SECONDS); descriptor }) { it.stream() })
            }
            assertTrue(opening.await(5, TimeUnit.SECONDS))
            caller.cancel()
            caller.join()
        }
        provide.countDown()
        awaitIdleWorker()
        assertEquals(1, descriptor.closes.get())
        assertEquals(0, descriptor.reads.get())
    }

    @Test
    fun readersShareAFewThreadsOfTheirOwnAndRefuseRatherThanWaitForMore() {
        val shared = NovaLauncherArtContentRead.readExecutor
        val readOn = ConcurrentLinkedQueue<String>()
        val stalled = List(NovaLauncherArtContentRead.MAX_READS) { BlockingInput() }
        runBlocking {
            val readers = stalled.map { input ->
                launch(Dispatchers.Default) {
                    NovaLauncherArtContentRead.read(esDe, own, ownAuthorities, shared, { null }) {
                        readOn += Thread.currentThread().name
                        input
                    }
                }
            }
            stalled.forEach { assertTrue(it.reading.await(5, TimeUnit.SECONDS)) }
            val asked = AtomicInteger()
            assertEquals(
                "every read thread waits on a provider",
                Read.Refused(Refusal.UNREADABLE),
                NovaLauncherArtContentRead.read(esDe, own, ownAuthorities, shared, { null }) {
                    asked.incrementAndGet()
                    ByteArrayInputStream(entry)
                },
            )
            assertEquals("so the provider is not asked", 0, asked.get())
            readers.forEach { it.cancel() }
            readers.joinAll()
        }
        stalled.forEach { assertTrue(it.released.await(5, TimeUnit.SECONDS)) }
        assertTrue("reads run on Nova's own threads: $readOn", readOn.all { it.startsWith("nova-launcher-entry-") })

        // Once the stuck reads end, their threads read again.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var again: Read
        do {
            again = runBlocking {
                NovaLauncherArtContentRead.read(esDe, own, ownAuthorities, shared, { null }) { ByteArrayInputStream(entry) }
            }
            if (again is Read.Entry) break
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        assertTrue(again is Read.Entry)
    }
}
