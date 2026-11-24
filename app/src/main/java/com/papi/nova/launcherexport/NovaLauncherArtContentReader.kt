package com.papi.nova.launcherexport

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Process
import android.provider.OpenableColumns
import com.papi.nova.BuildConfig
import com.papi.nova.PosterContentProvider
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Reads a `.art` entry a launcher handed to [com.papi.nova.ShortcutTrampoline] as a `content://`
 * URI, under [NovaLauncherArtContentPolicy].
 *
 * The provider's query, open and read run on [worker], by default at most
 * [NovaLauncherArtContentRead.MAX_READS] threads of their own, so a provider that never answers
 * holds one of those rather than a thread the rest of Nova needs. Cancelling the caller (the trampoline leaving)
 * cancels them at once rather than at the next read: the platform [CancellationSignal] of a query
 * or open in flight is cancelled, and the entry's descriptor or stream is closed, which also ends a
 * read blocked on it. A provider's cursor is closed by the read alone: closing it is a call into
 * the provider that waits for the provider, and the cancel runs on the thread that leaves. Nothing
 * is returned after a cancel; the caller gets the [CancellationException]. A provider that refuses
 * at run time is a refusal, never a crash.
 */
class NovaLauncherArtContentReader(
    private val access: Access,
    private val worker: Executor = NovaLauncherArtContentRead.readExecutor,
) {
    /** What the platform says, so tests can say it instead. */
    interface Access {
        val ownPackage: String
        val ownAuthorities: Set<String>
        fun providerPackage(authority: String): String?
        fun hasReadGrant(uri: Uri): Boolean

        /** The provider's display name for [uri]; [cancellation] cancels the query. */
        fun displayName(uri: Uri, cancellation: NovaLauncherReadCancellation): String?

        /** Opens [uri]; [cancellation] cancels the open, and closes what it opened. */
        fun open(uri: Uri, cancellation: NovaLauncherReadCancellation): InputStream?
    }

    suspend fun read(uri: Uri): NovaLauncherArtContentPolicy.Read {
        val authority = uri.authority
        val facts = NovaLauncherArtContentPolicy.Facts(
            scheme = uri.scheme,
            authority = authority,
            path = uri.path,
            providerPackage = authority?.takeIf { it.isNotEmpty() }?.let { platform { access.providerPackage(it) } },
            granted = platform { access.hasReadGrant(uri) } == true,
        )
        return NovaLauncherArtContentRead.read(
            facts = facts,
            ownPackage = access.ownPackage,
            ownAuthorities = access.ownAuthorities,
            worker = worker,
            displayName = { cancellation -> access.displayName(uri, cancellation) },
            open = { cancellation -> access.open(uri, cancellation) },
        )
    }

    private class AndroidAccess(private val context: Context) : Access {
        override val ownPackage: String = context.packageName

        override val ownAuthorities: Set<String> by lazy {
            val declared = runCatching {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(ownPackage, PackageManager.GET_PROVIDERS).providers
                    ?.flatMap { it.authority.orEmpty().split(';') }
                    .orEmpty()
            }.getOrDefault(emptyList())
            (declared + "${BuildConfig.APPLICATION_ID}.fileprovider" + PosterContentProvider.AUTHORITY)
                .filter { it.isNotBlank() }
                .toSet()
        }

        override fun providerPackage(authority: String): String? {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= 33) {
                pm.resolveContentProvider(authority, PackageManager.ComponentInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveContentProvider(authority, 0)
            }
            return info?.packageName
        }

        override fun hasReadGrant(uri: Uri): Boolean =
            context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                PackageManager.PERMISSION_GRANTED

        override fun displayName(uri: Uri, cancellation: NovaLauncherReadCancellation): String? {
            val signal = CancellationSignal()
            return NovaLauncherArtContentRead.queried(
                cancellation,
                cancel = signal::cancel,
                query = { context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal) },
            ) { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }

        override fun open(uri: Uri, cancellation: NovaLauncherReadCancellation): InputStream? {
            val signal = CancellationSignal()
            // What openInputStream does, with the signal passed through to the provider.
            return NovaLauncherArtContentRead.opened(
                cancellation,
                cancel = signal::cancel,
                open = { context.contentResolver.openAssetFileDescriptor(uri, "r", signal) },
                stream = { it.createInputStream() },
            )
        }
    }

    companion object {
        @Volatile
        private var accessForTest: ((Context) -> Access)? = null

        /** Tests say what the platform would; null goes back to asking it. */
        internal fun installForTest(factory: ((Context) -> Access)?) {
            accessForTest = factory
        }

        /**
         * A reader that holds [context]'s application, never [context] itself: a provider that
         * never answers keeps its read's thread, and would keep a finished trampoline with it.
         */
        fun forContext(context: Context): NovaLauncherArtContentReader {
            val application = context.applicationContext ?: context
            return NovaLauncherArtContentReader(accessForTest?.invoke(application) ?: AndroidAccess(application))
        }

        /** A platform answer, or null when the platform throws; cancellation is never swallowed. */
        private inline fun <T> platform(call: () -> T): T? = try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            null
        }
    }
}

/**
 * One read's cancellation. The provider calls register what cancels them; [cancel] runs all of it
 * once, on whichever thread cancels, and anything registered afterwards runs at once. What it runs
 * must not wait: cancelling a platform signal, or closing a descriptor or stream the read [hold]s.
 */
class NovaLauncherReadCancellation {
    private val lock = Any()
    private var cancelled = false
    private val actions = ArrayList<() -> Unit>()

    val isCancelled: Boolean get() = synchronized(lock) { cancelled }

    /** Runs [action] when the read is cancelled, or now if it already was. */
    fun onCancel(action: () -> Unit) {
        val runNow = synchronized(lock) {
            if (!cancelled) actions += action
            cancelled
        }
        if (runNow) quietly(action)
    }

    /**
     * Holds [closeable] for the read: closed by the read when it is done with it, or by the
     * cancellation if that comes first (at once if it already came), and only once either way.
     */
    fun <T : Closeable> hold(closeable: T): Held<T> = Held(closeable).also { onCancel(it::close) }

    /** Throws the read's cancellation when it was cancelled. */
    fun throwIfCancelled() {
        if (isCancelled) throw CancellationException("launcher entry read cancelled")
    }

    internal fun cancel() {
        val pending = synchronized(lock) {
            if (cancelled) return
            cancelled = true
            actions.toList().also { actions.clear() }
        }
        pending.forEach(::quietly)
    }

    private fun quietly(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            // Closing or cancelling something already gone; the read is over either way.
        }
    }

    /**
     * Something the read opened. Only the first [close] reaches [value], from whichever thread
     * gets there first; any other returns at once instead of waiting for it. [release] hands
     * [value] on, unclosed, to whatever closes it from then on, and no [close] reaches it after.
     */
    class Held<out T : Closeable> internal constructor(val value: T) : Closeable {
        private val state = AtomicInteger(OPEN)

        override fun close() {
            if (state.compareAndSet(OPEN, CLOSED)) value.close()
        }

        /** True when [value] was still open; nothing here closes it after that. */
        fun release(): Boolean = state.compareAndSet(OPEN, RELEASED)

        private companion object {
            const val OPEN = 0
            const val CLOSED = 1
            const val RELEASED = 2
        }
    }
}

/** The read itself, apart from [Uri], so its cancellation and refusals can be exercised alone. */
internal object NovaLauncherArtContentRead {
    /**
     * Entries read at once. A launch reads one, in milliseconds; past this many, providers are not
     * answering, and another read is refused rather than given a thread.
     */
    const val MAX_READS = 2

    /** The threads provider reads run on, shared by every reader in the process. */
    val readExecutor: Executor by lazy { newReadExecutor(MAX_READS) }

    /**
     * At most [maxReads] reads at once and none waiting: one more is rejected, which [read] refuses
     * as unreadable. Threads end after a while idle.
     */
    fun newReadExecutor(maxReads: Int): ThreadPoolExecutor {
        val threads = AtomicInteger()
        return ThreadPoolExecutor(0, maxReads, 30, TimeUnit.SECONDS, SynchronousQueue()) { runnable ->
            Thread(runnable, "nova-launcher-entry-${threads.incrementAndGet()}").apply { isDaemon = true }
        }
    }

    suspend fun read(
        facts: NovaLauncherArtContentPolicy.Facts,
        ownPackage: String,
        ownAuthorities: Set<String>,
        worker: Executor,
        displayName: (NovaLauncherReadCancellation) -> String?,
        open: (NovaLauncherReadCancellation) -> InputStream?,
    ): NovaLauncherArtContentPolicy.Read {
        // Everything but the name is decided before the provider is asked anything.
        NovaLauncherArtContentPolicy.check(facts.copy(displayName = NovaLauncherEntry.EXTENSION), ownPackage, ownAuthorities)
            ?.let { return NovaLauncherArtContentPolicy.Read.Refused(it) }
        currentCoroutineContext().ensureActive()
        val read = cancellable(worker) { cancellation ->
            val name = if (NovaLauncherArtContentPolicy.namesArt(facts.path)) null else askName(displayName, cancellation)
            NovaLauncherArtContentPolicy.check(facts.copy(displayName = name), ownPackage, ownAuthorities)
                ?.let { NovaLauncherArtContentPolicy.Read.Refused(it) }
                ?: readEntry(open, cancellation)
        }
        currentCoroutineContext().ensureActive()
        return read
    }

    /**
     * A provider query: [cancel] cancels it in flight, and [read] reads its result here, which is
     * then closed here. The cancellation never closes the result itself, since closing a provider's
     * cursor waits for the provider. A result that arrives after the cancel is closed unread.
     */
    fun <C : Closeable, R> queried(
        cancellation: NovaLauncherReadCancellation,
        cancel: () -> Unit,
        query: () -> C?,
        read: (C) -> R,
    ): R? {
        cancellation.onCancel(cancel)
        val result = query() ?: return null
        return result.use {
            cancellation.throwIfCancelled()
            read(it)
        }
    }

    /**
     * A provider open: [cancel] cancels it in flight, and [stream] makes the stream the read uses.
     * Until that stream exists, a cancel closes the descriptor itself, so a stuck construction ends
     * too; after that the stream, which reads and closes the same descriptor, is the one to close.
     * A descriptor whose stream cannot be made is closed here. Either way it is closed once.
     */
    fun <D : Closeable> opened(
        cancellation: NovaLauncherReadCancellation,
        cancel: () -> Unit,
        open: () -> D?,
        stream: (D) -> InputStream,
    ): InputStream? {
        cancellation.onCancel(cancel)
        val descriptor = cancellation.hold(open() ?: return null)
        val input = try {
            stream(descriptor.value)
        } catch (error: Throwable) {
            try { descriptor.close() } catch (closing: Throwable) { error.addSuppressed(closing) }
            throw error
        }
        // Not released: cancelled meanwhile, which closed the descriptor and so the stream.
        if (!descriptor.release()) throw CancellationException("launcher entry read cancelled")
        return input
    }

    private fun askName(
        displayName: (NovaLauncherReadCancellation) -> String?,
        cancellation: NovaLauncherReadCancellation,
    ): String? {
        cancellation.throwIfCancelled()
        return try {
            displayName(cancellation)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A provider that will not name the file has not named it .art.
            cancellation.throwIfCancelled()
            null
        }
    }

    private fun readEntry(
        open: (NovaLauncherReadCancellation) -> InputStream?,
        cancellation: NovaLauncherReadCancellation,
    ): NovaLauncherArtContentPolicy.Read {
        val bytes = try {
            cancellation.throwIfCancelled()
            val input = open(cancellation) ?: return refused(NovaLauncherArtContentPolicy.Refusal.UNREADABLE, cancellation)
            cancellation.hold(input).use {
                NovaLauncherArtContentPolicy.readBounded(input, NovaLauncherEntry.MAX_BYTES, cancellation::throwIfCancelled)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            return refused(NovaLauncherArtContentPolicy.Refusal.NOT_GRANTED, cancellation)
        } catch (e: IOException) {
            return refused(NovaLauncherArtContentPolicy.Refusal.UNREADABLE, cancellation)
        } catch (e: RuntimeException) {
            // A provider refusing at run time (unknown URI, its own state, a cancellation of its own).
            return refused(NovaLauncherArtContentPolicy.Refusal.UNREADABLE, cancellation)
        }
        cancellation.throwIfCancelled()
        return NovaLauncherArtContentPolicy.parse(bytes)
    }

    /** A failure caused by cancelling is the cancellation, not a refusal to show. */
    private fun refused(
        refusal: NovaLauncherArtContentPolicy.Refusal,
        cancellation: NovaLauncherReadCancellation,
    ): NovaLauncherArtContentPolicy.Read {
        cancellation.throwIfCancelled()
        return NovaLauncherArtContentPolicy.Read.Refused(refusal)
    }

    /**
     * Runs [block] on [worker] and waits for it. If the caller is cancelled while waiting, the
     * read's cancellation runs straight away on the cancelling thread, and the caller resumes with
     * the cancellation instead of [block]'s result, which is dropped. A worker with no thread to
     * spare is a refusal.
     */
    private suspend fun cancellable(
        worker: Executor,
        block: (NovaLauncherReadCancellation) -> NovaLauncherArtContentPolicy.Read,
    ): NovaLauncherArtContentPolicy.Read = suspendCancellableCoroutine { continuation ->
        val cancellation = NovaLauncherReadCancellation()
        continuation.invokeOnCancellation { cancellation.cancel() }
        try {
            worker.execute { continuation.resumeWith(runCatching { block(cancellation) }) }
        } catch (e: RejectedExecutionException) {
            continuation.resumeWith(Result.success(NovaLauncherArtContentPolicy.Read.Refused(NovaLauncherArtContentPolicy.Refusal.UNREADABLE)))
        }
    }
}
