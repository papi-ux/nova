package com.papi.nova.binding.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * #352: the decoder's surface and the upscaler change hands in order.
 *
 * A fake decoder records which surface it writes into, and a fake upscaler fails the test if it is
 * closed while that decoder still writes into its texture. The fake decoder fails the test if it is
 * handed the stream's surface while an upscaler still holds it, and the fake upscaler only lets go of
 * the stream's surface when its close is confirmed: a close that times out keeps holding it. The
 * sequences are the renderer's own: setup, a fallback and its restart, a configure the decoder
 * refuses, a flush, a surface lost, a start or close that times out, and the end of a session.
 */
class MediaCodecUpscalerRouteTest {

    private val direct = "window"

    /** Configured with at most one surface; stop, reset and release all leave it writing into nothing. */
    private inner class FakeDecoder {
        var writesInto: String? = null
        val history = mutableListOf<String>()

        fun configure(surface: String?) {
            assertNull("configured over a live surface", writesInto)
            if (surface == direct) {
                for (u in upscalers) assertFalse("the window still has an upscaler's EGL surface on it", u.holdsWindow)
            }
            writesInto = surface
            history += "configure $surface"
        }

        fun stop() {
            writesInto = null
            history += "stop"
        }
    }

    /**
     * Holds the stream's surface from the moment it is built until a close confirms its release. A close
     * that times out ([confirms] false) keeps holding it; its teardown can finish later ([finishLate]).
     */
    private inner class FakeUpscaler(override val inputSurface: String = "texture") : MediaCodecUpscalerRoute.Upscaler<String> {
        override var failure: MediaCodecUpscalerPolicy.Fallback? = null
        var holdsWindow = true
        var confirms = true
        var closed = 0
        var detached = 0
        var flushed = 0
        var released = 0L
        var duringClose: (() -> Unit)? = null

        init {
            upscalers += this
        }

        override fun frameReleased(targetNs: Long): Long = ++released

        override fun decoderFlushed() {
            flushed++
        }

        override fun checkHealth(nowNs: Long) {}

        // Letting go early on a lost surface is not a confirmed release.
        override fun detachOutput() {
            detached++
        }

        override fun close(): Boolean {
            assertTrue("closed while the decoder writes into its texture", decoder.writesInto != inputSurface)
            closed++
            duringClose?.invoke()
            if (confirms) holdsWindow = false
            return !holdsWindow
        }

        /** The queued teardown finally runs. */
        fun finishLate() {
            confirms = true
        }
    }

    private val upscalers = mutableListOf<FakeUpscaler>()
    private val decoder = FakeDecoder()
    private val upscaler = FakeUpscaler()
    private val route = MediaCodecUpscalerRoute<String>()

    /** The renderer's configure: the route's answer, and no decoder at all for an unreleased surface. */
    private fun configure(): MediaCodecUpscalerRoute.DecoderOutput<String> {
        val output = route.outputForDecoder(direct)
        when (output) {
            is MediaCodecUpscalerRoute.DecoderOutput.Texture -> decoder.configure(output.surface)
            is MediaCodecUpscalerRoute.DecoderOutput.Direct -> decoder.configure(output.surface)
            MediaCodecUpscalerRoute.DecoderOutput.Unreleased -> decoder.history += "refused"
        }
        return output
    }

    private fun install() = route.install(upscaler)

    private fun stop() {
        decoder.stop()
        route.decoderDetached()
    }

    @Test fun withoutAnUpscalerTheDecoderWritesIntoTheWindowAsBefore() {
        upscaler.holdsWindow = false // never installed, never built on the window
        val output = configure()
        assertFalse((output as MediaCodecUpscalerRoute.DecoderOutput.Direct).afterRelease)
        assertEquals(direct, decoder.writesInto)
        assertNull(route.active)
        assertFalse(route.installed)
        assertFalse(route.requestFallback(MediaCodecUpscalerPolicy.Fallback.SLOW))
        assertNull("nothing asked, so nothing fell back", route.fallback)
        stop()
        assertTrue(route.close())
    }

    @Test fun aWorkingUpscalerTakesTheFramesUntilTheSessionEnds() {
        install()
        configure()
        assertEquals("texture", decoder.writesInto)
        assertSame(upscaler, route.active)
        assertEquals(1L, route.active!!.frameReleased(0))

        // The surface goes first: the upscaler lets go of the window, the texture stays.
        route.detachOutput()
        assertEquals(1, upscaler.detached)
        assertEquals(0, upscaler.closed)
        assertEquals("texture", decoder.writesInto)

        try {
            route.close()
            fail("closed the upscaler before the decoder was released")
        } catch (_: IllegalStateException) {
        }
        assertEquals(0, upscaler.closed)

        stop()
        assertTrue(route.close())
        assertEquals(1, upscaler.closed)
        assertTrue(route.close())
        assertEquals("closed once", 1, upscaler.closed)
        assertNull(route.fallback)
        assertFalse(route.outputUnreleased)
    }

    @Test fun aFailureMidStreamDropsFramesUntilTheRestartThenGoesDirectOnceReleased() {
        install()
        configure()
        upscaler.failure = MediaCodecUpscalerPolicy.Fallback.SLOW

        assertTrue("the decoder writes into the texture, so it must restart", route.requestFallback(upscaler.failure!!))
        assertNull("frames released meanwhile are dropped, not handed over", route.active)
        assertTrue(route.installed)
        assertEquals("not closed while the decoder still writes into it", 0, upscaler.closed)
        assertFalse("asked once", route.requestFallback(MediaCodecUpscalerPolicy.Fallback.GPU_ERROR))

        // The renderer's restart: stop, then configure again.
        stop()
        assertEquals(1, upscaler.closed)
        val output = configure()
        assertTrue("the hand-over follows a confirmed release", (output as MediaCodecUpscalerRoute.DecoderOutput.Direct).afterRelease)
        assertEquals(direct, decoder.writesInto)
        assertFalse(route.installed)
        assertEquals(MediaCodecUpscalerPolicy.Fallback.SLOW, route.fallback)
        assertEquals(listOf("configure texture", "stop", "configure window"), decoder.history)

        stop()
        assertTrue(route.close())
        assertEquals(1, upscaler.closed)
    }

    @Test fun aCloseThatTimesOutIsNotAReleaseAndTheWindowIsNeverHandedOn() {
        install()
        configure()
        upscaler.failure = MediaCodecUpscalerPolicy.Fallback.STALLED
        upscaler.confirms = false
        assertTrue(route.requestFallback(MediaCodecUpscalerPolicy.Fallback.STALLED))
        stop()
        assertEquals(1, upscaler.closed)
        assertTrue("a timeout leaves it holding the window", upscaler.holdsWindow)

        assertTrue(route.outputUnreleased)
        assertSame("no decoder may take the window", MediaCodecUpscalerRoute.DecoderOutput.Unreleased, configure())
        assertNull(decoder.writesInto)
        // Every later configure, a reset or a recreated decoder, is refused too.
        assertSame(MediaCodecUpscalerRoute.DecoderOutput.Unreleased, configure())
        assertEquals(listOf("configure texture", "stop", "refused", "refused"), decoder.history)
        // Frames are dropped, never shown directly, while the window may still be held.
        assertTrue(route.installed)
        assertNull(route.active)

        // The end of the session asks again and keeps it if its teardown has still not finished.
        assertFalse(route.close())
        assertEquals(2, upscaler.closed)
        assertTrue(upscaler.holdsWindow)
        try {
            route.install(FakeUpscaler("another"))
            fail("a second upscaler replaced the unreleased one")
        } catch (_: IllegalStateException) {
        }
    }

    @Test fun aTeardownThatFinishesLateIsReportedButNeverTurnsIntoAHandOff() {
        install()
        configure()
        upscaler.confirms = false
        assertTrue(route.requestFallback(MediaCodecUpscalerPolicy.Fallback.GPU_ERROR))
        stop()
        assertTrue(route.outputUnreleased)

        upscaler.finishLate()
        // The session already failed: a late release does not make the window a fallback after all.
        assertSame(MediaCodecUpscalerRoute.DecoderOutput.Unreleased, configure())
        assertTrue(route.outputUnreleased)
        assertNull(decoder.writesInto)

        // Only the end of the session sees it, and lets the kept upscaler go.
        assertTrue(route.close())
        assertFalse(upscaler.holdsWindow)
        assertEquals(2, upscaler.closed)
        assertTrue("the failure stays recorded", route.outputUnreleased)
        assertTrue(route.close())
        assertEquals("nothing left to ask", 2, upscaler.closed)
    }

    @Test fun theUpscalerStaysTheOwnerWhileItsCloseRuns() {
        install()
        configure()
        upscaler.duringClose = {
            assertTrue("cleared before its close returned", route.installed)
            assertNull("frames must be dropped while it closes", route.active)
        }
        assertTrue(route.requestFallback(MediaCodecUpscalerPolicy.Fallback.SLOW))
        stop()
        assertEquals(1, upscaler.closed)
        assertFalse(route.installed)
    }

    @Test fun aStartThatTimedOutInsideTheWindowCallFailsTheSessionUnlessItsCloseConfirms() {
        // The start gave up while its thread was still inside eglCreateWindowSurface.
        upscaler.failure = MediaCodecUpscalerPolicy.Fallback.INIT_TIMEOUT
        upscaler.confirms = false
        install()
        assertFalse("nothing attached: it closes at once", route.requestFallback(upscaler.failure!!))
        assertTrue(route.outputUnreleased)
        assertSame(MediaCodecUpscalerRoute.DecoderOutput.Unreleased, configure())
        assertNull(decoder.writesInto)
        assertEquals(MediaCodecUpscalerPolicy.Fallback.INIT_TIMEOUT, route.fallback)
    }

    @Test fun aStartThatTimedOutButReleasedInTimeGoesDirect() {
        upscaler.failure = MediaCodecUpscalerPolicy.Fallback.INIT_TIMEOUT
        install()
        assertFalse(route.requestFallback(upscaler.failure!!))
        assertFalse(route.outputUnreleased)
        val output = configure()
        assertTrue((output as MediaCodecUpscalerRoute.DecoderOutput.Direct).afterRelease)
        assertEquals(direct, decoder.writesInto)
        assertEquals(MediaCodecUpscalerPolicy.Fallback.INIT_TIMEOUT, route.fallback)
    }

    @Test fun aFailureNobodyReportedIsStillCaughtAtTheNextConfigure() {
        install()
        configure()
        upscaler.failure = MediaCodecUpscalerPolicy.Fallback.SURFACE_CHANGED
        // A restart for another reason, such as a recoverable codec exception.
        stop()
        configure()
        assertEquals(direct, decoder.writesInto)
        assertEquals(1, upscaler.closed)
        assertEquals(MediaCodecUpscalerPolicy.Fallback.SURFACE_CHANGED, route.fallback)
    }

    @Test fun aFailureNobodyReportedWhoseCloseTimesOutIsRefusedToo() {
        install()
        configure()
        upscaler.failure = MediaCodecUpscalerPolicy.Fallback.SURFACE_CHANGED
        upscaler.confirms = false
        stop()
        assertSame(MediaCodecUpscalerRoute.DecoderOutput.Unreleased, configure())
        assertNull(decoder.writesInto)
    }

    @Test fun aRestartForAnotherReasonKeepsAHealthyUpscaler() {
        install()
        configure()
        stop()
        configure()
        assertEquals("texture", decoder.writesInto)
        assertEquals(0, upscaler.closed)
        assertSame(upscaler, route.active)
        route.active!!.decoderFlushed()
        assertEquals(1, upscaler.flushed)
    }

    @Test fun aDecoderThatRefusesTheTextureIsConfiguredOnTheWindowInstead() {
        install()
        val refused = route.outputForDecoder(direct) as MediaCodecUpscalerRoute.DecoderOutput.Texture
        decoder.history += "refused ${refused.surface}"
        // tryConfigureDecoder released the decoder that refused it.
        route.decoderDetached()
        assertFalse("nothing writes into it, so it closes now", route.requestFallback(MediaCodecUpscalerPolicy.Fallback.CONFIGURE_FAILED))
        assertEquals(1, upscaler.closed)
        configure()
        assertEquals(direct, decoder.writesInto)
        assertEquals(MediaCodecUpscalerPolicy.Fallback.CONFIGURE_FAILED, route.fallback)
    }

    @Test fun aDecoderThatRefusesTheTextureIsNotGivenTheWindowWhileItIsHeld() {
        install()
        route.outputForDecoder(direct)
        route.decoderDetached()
        upscaler.confirms = false
        assertFalse(route.requestFallback(MediaCodecUpscalerPolicy.Fallback.CONFIGURE_FAILED))
        assertSame(MediaCodecUpscalerRoute.DecoderOutput.Unreleased, configure())
        assertNull(decoder.writesInto)
    }

    @Test fun configuringOverALiveTextureIsRefused() {
        install()
        configure()
        try {
            route.outputForDecoder(direct)
            fail("handed out a surface while the decoder still writes into the texture")
        } catch (_: IllegalStateException) {
        }
        try {
            route.install(FakeUpscaler("another"))
            fail("installed a second upscaler")
        } catch (_: IllegalStateException) {
        }
    }

    @Test fun aRefusalAtSetupIsRecordedOnceAndTheFirstReasonWins() {
        upscaler.holdsWindow = false // never built
        route.refuse(MediaCodecUpscalerPolicy.Fallback.STREAM_FORMAT)
        route.refuse(MediaCodecUpscalerPolicy.Fallback.INIT_FAILED)
        configure()
        assertEquals(direct, decoder.writesInto)
        assertEquals(MediaCodecUpscalerPolicy.Fallback.STREAM_FORMAT, route.fallback)
    }

    @Test fun aSetupThatFailsClosesTheUpscalerWithoutADecoder() {
        install()
        assertTrue(route.close())
        assertEquals(1, upscaler.closed)
        assertFalse(route.installed)
    }

    @Test fun anUnreleasedSurfaceEndsTheSessionInsteadOfLookingLikeACodecFault() {
        val exception = MediaCodecUpscalerRoute.UnreleasedOutputException::class.java
        // The recovery retries IllegalStateException and stops on IllegalArgumentException; this is neither.
        assertFalse(IllegalStateException::class.java.isAssignableFrom(exception))
        assertFalse(IllegalArgumentException::class.java.isAssignableFrom(exception))
        assertTrue(RuntimeException::class.java.isAssignableFrom(exception))
        assertEquals(-352, MediaCodecUpscalerPolicy.ERROR_OUTPUT_UNRELEASED)
    }
}
