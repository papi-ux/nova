package com.papi.nova.binding.video

/**
 * Which surface the decoder writes into while an upscaler may stand between it and the stream's
 * surface (#352), and when that upscaler may be let go.
 *
 * With an upscaler, the decoder writes into the upscaler's texture surface and the upscaler draws into
 * the stream's surface. A surface takes one producer at a time, so the two change hands in order:
 *
 * - The upscaler is closed only when no decoder writes into its texture: after the decoder was stopped,
 *   reset or released ([decoderDetached]), never while it is configured with it.
 * - The stream's surface is handed to a decoder ([outputForDecoder]) only once no upscaler holds it:
 *   none was installed, or a failed or retiring one was closed and its close confirmed that its EGL
 *   window on the stream's surface is gone and cannot come back.
 * - A close that cannot confirm that in its bounded time is not a release. The upscaler is kept for its
 *   own teardown to finish whenever it does, and for the rest of the session the stream's surface is
 *   [DecoderOutput.Unreleased]: the caller ends the session instead of falling back to direct output.
 *   A teardown that completes later lets [close] report it, and changes nothing else.
 * - A failure while the decoder is configured with the texture ([requestFallback]) asks the caller for
 *   a decoder restart; until it happens, [active] is null so frames are dropped rather than handed to
 *   an upscaler that has stopped drawing.
 *
 * Generic over the surface type, so the rules are tested without a decoder or a GPU.
 */
internal class MediaCodecUpscalerRoute<S : Any> {

    /** What the route needs of an upscaler. */
    interface Upscaler<S : Any> {
        /** The surface the decoder writes into. */
        val inputSurface: S

        /** The first reason it stopped drawing, or null while it draws. */
        val failure: MediaCodecUpscalerPolicy.Fallback?

        /** The timestamp to release a frame into [inputSurface] with, for a frame meant to show at [targetNs]. */
        fun frameReleased(targetNs: Long): Long

        /** The decoder failed to release the frame stamped [releasedNs]: it will never arrive. */
        fun releaseFailed(releasedNs: Long) {}

        /** The decoder was flushed, stopped, reset or released: frames it released before are no longer owed. */
        fun decoderFlushed()

        /** Polls for a frame stuck in flight; called from the decoder's threads. */
        fun checkHealth(nowNs: Long)

        /** The stream's surface is going away: stop drawing into it, keep the texture. */
        fun detachOutput()

        /**
         * Lets go of everything, waiting a bounded time, and only once nothing writes into
         * [inputSurface]. True only when its hold on the stream's surface is positively released and
         * can never come back; false when that was not confirmed in time, with its teardown still
         * queued. It may be called again to ask, within the same bound, whether that teardown finished.
         */
        fun close(): Boolean
    }

    /** Where the decoder may write, as [outputForDecoder] decides it. */
    sealed class DecoderOutput<out S : Any> {
        /** The upscaler's texture. */
        class Texture<S : Any>(val surface: S) : DecoderOutput<S>()

        /**
         * The stream's own surface, which no upscaler holds. [afterRelease] for the first hand-over after
         * an upscaler that held it had its release confirmed.
         */
        class Direct<S : Any>(val surface: S?, val afterRelease: Boolean) : DecoderOutput<S>()

        /** An upscaler's hold on the stream's surface was never confirmed released: no decoder may take it. */
        object Unreleased : DecoderOutput<Nothing>()
    }

    /**
     * Thrown where a decoder would be configured onto a stream surface that [DecoderOutput.Unreleased]
     * withholds. Deliberately not an IllegalStateException or IllegalArgumentException: the decoder's
     * recovery treats those as codec faults and would retry, and this must end the session instead.
     */
    class UnreleasedOutputException :
        RuntimeException("An upscaler's hold on the stream surface was not confirmed released")

    private val lock = Any()

    @Volatile private var upscaler: Upscaler<S>? = null

    @Volatile private var retiring = false

    /** Whether the configured decoder writes into the installed upscaler's texture. */
    private var decoderAttached = false

    /** An upscaler whose close was not confirmed, kept for its eventual teardown. */
    private var unreleased: Upscaler<S>? = null

    /** A confirmed release no decoder has been handed the stream's surface after yet. */
    private var releaseConfirmed = false

    /** Why upscaling stopped after the session asked for it, the first reason only. */
    @Volatile var fallback: MediaCodecUpscalerPolicy.Fallback? = null
        private set

    /**
     * Whether an upscaler's close in this session could not confirm the stream's surface was released.
     * Once true it stays true for the session, even if that teardown finishes later.
     */
    @Volatile var outputUnreleased = false
        private set

    /** The upscaler frames go to, or null: none, or one waiting for the decoder to restart without it. */
    val active: Upscaler<S>?
        get() = if (retiring) null else upscaler

    /**
     * Whether an upscaler holds or may still hold the stream's surface: installed, retiring, or closed
     * without confirmation. While true and [active] is null, frames are dropped, never shown directly.
     */
    val installed: Boolean
        get() = upscaler != null || outputUnreleased

    /**
     * Takes any upscaler that was built, before any decoder is configured with it. A failed one too: it
     * may have taken the stream's surface before it failed, so only its confirmed close gives it back.
     */
    fun install(candidate: Upscaler<S>) = synchronized(lock) {
        check(upscaler == null && unreleased == null) { "An upscaler is already installed" }
        check(!decoderAttached) { "A decoder is configured with an upscaler" }
        upscaler = candidate
        retiring = false
    }

    /** Records why a session that asked never got an upscaler built. */
    fun refuse(reason: MediaCodecUpscalerPolicy.Fallback) = synchronized(lock) {
        if (fallback == null) fallback = reason
    }

    /**
     * Stops upscaling for [reason]. Returns true when the decoder writes into the upscaler's texture and
     * must be restarted; false when there was nothing to stop, it was already stopping, or no decoder was
     * attached and the upscaler was closed at once, confirmed or not ([outputUnreleased] says which).
     */
    fun requestFallback(reason: MediaCodecUpscalerPolicy.Fallback): Boolean = synchronized(lock) {
        if (upscaler == null || retiring) return@synchronized false
        retiring = true
        if (fallback == null) fallback = reason
        if (decoderAttached) {
            true
        } else {
            retireLocked()
            false
        }
    }

    /**
     * Where to configure a decoder: the upscaler's texture while it draws; the stream's surface [direct]
     * once no upscaler holds it; or [DecoderOutput.Unreleased]. A failed or retiring upscaler is closed
     * first, and only a confirmed close hands the stream's surface on.
     */
    fun outputForDecoder(direct: S?): DecoderOutput<S> = synchronized(lock) {
        check(!decoderAttached) { "A decoder still writes into the upscaler's texture" }
        if (outputUnreleased) return@synchronized DecoderOutput.Unreleased
        val current = upscaler
        if (current != null && (retiring || current.failure != null)) {
            if (fallback == null) fallback = current.failure
            if (!retireLocked()) return@synchronized DecoderOutput.Unreleased
        }
        val scaler = upscaler
        if (scaler != null) {
            decoderAttached = true
            DecoderOutput.Texture(scaler.inputSurface)
        } else {
            val afterRelease = releaseConfirmed
            releaseConfirmed = false
            DecoderOutput.Direct(direct, afterRelease)
        }
    }

    /**
     * The decoder was stopped, reset or released, and that call returned: it writes into nothing until
     * configured again. Never called for a stop, reset or release that threw.
     */
    fun decoderDetached() = synchronized(lock) {
        decoderAttached = false
        if (retiring) retireLocked()
    }

    /** The stream's surface is going away. Never waits on the decoder's locks. */
    fun detachOutput() {
        upscaler?.detachOutput()
    }

    /**
     * The end of the session, once the decoder has been released. True when every upscaler of the
     * session is confirmed released; false keeps an unconfirmed one for its eventual teardown.
     */
    fun close(): Boolean = synchronized(lock) {
        check(!decoderAttached) { "Closing the upscaler while a decoder writes into its texture" }
        retireLocked()
        val stranded = unreleased
        if (stranded != null && stranded.close()) unreleased = null
        unreleased == null
    }

    /**
     * Closes the installed upscaler, which stays the owner until its close returns: true when its release
     * is confirmed, false when it is kept, unconfirmed, for its eventual teardown.
     */
    private fun retireLocked(): Boolean {
        val current = upscaler ?: return true
        retiring = true
        val released = current.close()
        if (released) {
            releaseConfirmed = true
        } else {
            // A timeout is not a release: keep it, and keep the stream's surface from every decoder.
            unreleased = current
            outputUnreleased = true
        }
        upscaler = null
        retiring = false
        return released
    }
}
