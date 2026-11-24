package com.papi.nova.binding.video

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #352 as text: where MediaCodecDecoderRenderer hands its surfaces to and from the upscaler, and where
 * the GL upscaler confirms that it gave the stream's surface back.
 *
 * [MediaCodecUpscalerRouteTest] proves the route's rules with fakes; this holds the renderer to calling
 * them in the right places, in the right order, since a decoder and a GPU cannot be run in a JVM test.
 */
class MediaCodecDecoderRendererUpscalerSourceGuardTest {
    private val source: String
        get() = File("src/main/java/com/papi/nova/binding/video/MediaCodecDecoderRenderer.kt").readText()

    private val gl: String
        get() = File("src/main/java/com/papi/nova/binding/video/MediaCodecGlesUpscaler.kt").readText()

    private fun body(signature: String, text: String = source) = text.substringAfter(signature).substringBefore("\n    }\n")

    private fun assertInOrder(text: String, vararg steps: String) {
        var at = -1
        for (step in steps) {
            val next = text.indexOf(step, at + 1)
            assertTrue("'$step' missing or out of order", next > at)
            at = next
        }
    }

    @Test fun everyFrameShownGoesThroughTheOneRoutingPoint() {
        val render = body("private fun renderOutputBuffer(bufferIndex: Int, timestampNs: Long?): Boolean {")
        val drop = body("private fun dropFrame(bufferIndex: Int, intentional: Boolean = false) {")
        val calls = Regex("""releaseOutputBuffer\(""").findAll(source).count()
        val routed = Regex("""releaseOutputBuffer\(""").findAll(render).count() +
            Regex("""releaseOutputBuffer\(""").findAll(drop).count()
        assertEquals("a frame released outside renderOutputBuffer and dropFrame bypasses the upscaler", calls, routed)
        assertTrue(drop.contains("videoDecoder!!.releaseOutputBuffer(bufferIndex, false)"))
        // Without an upscaler, exactly the calls there were before.
        assertInOrder(
            render,
            "if (!upscalers.installed) {",
            "videoDecoder!!.releaseOutputBuffer(bufferIndex, true)",
            "videoDecoder!!.releaseOutputBuffer(bufferIndex, timestampNs)",
            "return",
            "val upscaler = upscalers.active",
            "videoDecoder!!.releaseOutputBuffer(bufferIndex, false)",
            "upscaler.frameReleased(timestampNs ?: System.nanoTime())",
        )
    }

    @Test fun theDecoderIsConfiguredWithTheSurfaceTheRouteHandsOutAndNeverAnUnreleasedOne() {
        val configure = body("private fun configureAndStartDecoder(format: MediaFormat) {")
        assertInOrder(
            configure,
            "when (val output = upscalers.outputForDecoder(renderTarget)) {",
            "is MediaCodecUpscalerRoute.DecoderOutput.Texture -> output.surface",
            "is MediaCodecUpscalerRoute.DecoderOutput.Direct -> {",
            "MediaCodecUpscalerRoute.DecoderOutput.Unreleased -> throw MediaCodecUpscalerRoute.UnreleasedOutputException()",
            "videoDecoder!!.configure(format, outputSurface, null, 0)",
        )
        assertEquals(1, Regex("""videoDecoder!!\.configure\(""").findAll(source).count())
        assertFalse(source.contains("videoDecoder!!.configure(format, renderTarget"))
        // The frame-rate hint stays on the stream's own surface.
        assertTrue(configure.contains("applySurfaceFrameRate(renderTarget, targetFps)"))
        // Only the route closes an upscaler, and only after asking whether its release was confirmed.
        assertEquals(
            listOf("upscalers.close()", "upscalers.close()"),
            Regex("""[A-Za-z_]+\.close\(\)""").findAll(source).map { it.value }.toList(),
        )
    }

    @Test fun anUnreleasedSurfaceFailsSetupAndEndsARecoveredSessionInsteadOfFallingBack() {
        val setup = body("override fun setup(format: Int, width: Int, height: Int, redrawRate: Int): Int {")
        assertInOrder(
            setup,
            "setupUpscaler()",
            "if (upscalers.outputUnreleased) {",
            "return MediaCodecUpscalerPolicy.ERROR_OUTPUT_UNRELEASED",
            "initializeDecoder(false)",
            "} catch (_: MediaCodecUpscalerRoute.UnreleasedOutputException) {",
            "return MediaCodecUpscalerPolicy.ERROR_OUTPUT_UNRELEASED",
        )
        val build = body("private fun setupUpscaler() {")
        assertInOrder(
            build,
            "MediaCodecUpscalerPolicy.admit(",
            "MediaCodecGlesUpscaler.create(",
            "upscalers.install(upscaler)",
            "upscaler.failure?.let { upscalers.requestFallback(it) }",
        )

        val recovery = body("private fun doCodecRecoveryIfRequired(quiescenceFlag: Int): Boolean {")
        val handled = Regex("""catch \(_: MediaCodecUpscalerRoute\.UnreleasedOutputException\) \{\s*endSessionForUnreleasedOutput\(\)""")
        assertEquals("the restart, the reset and the recreate each end the session", 3, handled.findAll(recovery).count())
        // Each ahead of the codec-fault handlers, which would retry, crash or quietly stop.
        for (path in listOf("videoDecoder!!.stop()", "videoDecoder!!.reset()", "val err = initializeDecoder(true)")) {
            assertInOrder(recovery, path, "catch (_: MediaCodecUpscalerRoute.UnreleasedOutputException) {", "catch (e: IllegalArgumentException) {")
        }
        val end = body("private fun endSessionForUnreleasedOutput() {")
        assertInOrder(
            end,
            "stopping = true",
            "codecRecoveryType.set(CR_RECOVERY_TYPE_NONE)",
            "MoonBridge.bridgeClConnectionTerminated(MediaCodecUpscalerPolicy.ERROR_OUTPUT_UNRELEASED)",
        )
        assertFalse(end.contains("configure"))
        val fallback = body("private fun fallBackToDirect(reason: MediaCodecUpscalerPolicy.Fallback) {")
        assertFalse("a fallback is not claimed before the release is confirmed", fallback.contains("back to direct output"))
    }

    @Test fun everyStopResetAndReleaseIsReportedOnlyAfterItReturned() {
        val recovery = body("private fun doCodecRecoveryIfRequired(quiescenceFlag: Int): Boolean {")
        assertInOrder(recovery, "videoDecoder!!.flush()", "upscalers.active?.decoderFlushed()")
        assertInOrder(recovery, "videoDecoder!!.stop()", "upscalers.decoderDetached()", "configureAndStartDecoder(configuredFormat!!)")
        assertInOrder(recovery, "videoDecoder!!.reset()", "upscalers.decoderDetached()", "configureAndStartDecoder(configuredFormat!!)")
        assertInOrder(recovery, "videoDecoder!!.release()", "upscalers.decoderDetached()", "initializeDecoder(true)")
        val tryConfigure = body("    private fun tryConfigureDecoder(")
        assertInOrder(
            tryConfigure,
            "} finally {",
            "if (!configured && videoDecoder != null) {",
            "videoDecoder!!.release()",
            "videoDecoder = null",
            "upscalers.decoderDetached()",
        )
        val cleanup = body("override fun cleanup() {")
        assertInOrder(cleanup, "videoDecoder!!.release()", "upscalers.decoderDetached()", "if (!upscalers.close()) {")
        assertFalse("a release that throws must not be followed by a detach", cleanup.contains("finally") || cleanup.contains("try"))
        // Each report directly follows the call it reports, with nothing between that could have thrown.
        val reports = Regex("""\n(\s*)([^\n]+)\n\s*(?://[^\n]*\n\s*)*upscalers\.decoderDetached\(\)""").findAll(source)
            .map { it.groupValues[2].trim() }.toList()
        assertEquals(
            listOf("videoDecoder = null", "videoDecoder!!.stop()", "videoDecoder!!.reset()", "videoDecoder!!.release()", "videoDecoder!!.release()"),
            reports,
        )
    }

    @Test fun aRefusedTextureIsRetriedOnTheWindowWithoutThrowing() {
        val initialize = body("fun initializeDecoder(throwOnCodecError: Boolean): Int {")
        assertTrue(initialize.contains("!newFormat && throwOnCodecError && !upscalers.installed"))
        assertInOrder(
            initialize,
            "if (upscalers.installed) {",
            "fallBackToDirect(MediaCodecUpscalerPolicy.Fallback.CONFIGURE_FAILED)",
            "continue",
            "if (!newFormat) {",
        )
    }

    @Test fun aFallbackIsAnExpectedRestartNotACrashRecovery() {
        val fallback = body("private fun fallBackToDirect(reason: MediaCodecUpscalerPolicy.Fallback) {")
        assertInOrder(
            fallback,
            "if (upscalers.requestFallback(reason)) {",
            "codecRecoveryAttempts = 0",
            "codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESTART)",
            "codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESTART)",
        )
        val poll = body("private fun pollUpscaler() {")
        assertTrue(poll.contains("upscaler.checkHealth(nowNs)"))
        assertTrue(poll.contains("upscaler.failure?.let(::fallBackToDirect)"))
        val loop = source.substringAfter("while (!stopping) {").substringBefore("dequeueOutputBuffer")
        assertTrue("the renderer thread polls before every dequeue", loop.contains("pollUpscaler()"))
        assertInOrder(source, "outputFormat = videoDecoder!!.outputFormat", "checkUpscalerOutputFormat(outputFormat!!)")
        val hdr = body("override fun setHdrMode(enabled: Boolean, hdrMetadata: ByteArray?) {")
        assertInOrder(hdr, "if (enabled && upscalers.active != null) {", "fallBackToDirect(MediaCodecUpscalerPolicy.Fallback.HDR_MODE)")
    }

    @Test fun theSurfaceGoesFirstAndTheTextureOnlyAfterTheDecoder() {
        val prepare = body("override fun prepareForStop() {")
        // Before anything that can wait on the decoder's threads.
        assertInOrder(prepare, "stopPrepared.compareAndSet(false, true)", "upscalers.detachOutput()", "synchronized(codecRecoveryMonitor)")
        val setup = body("override fun setup(format: Int, width: Int, height: Int, redrawRate: Int): Int {")
        assertInOrder(setup, "setupUpscaler()", "initializeDecoder(false)", "upscalers.close()")
    }

    @Test fun theGlUpscalersCloseConfirmsTheReleaseAndATimeoutIsNotOne() {
        val close = body("override fun close(): Boolean {", gl)
        assertInOrder(
            close,
            "if (!closeRequested) {",
            "outputReleased = teardown()",
            "tornDown.countDown()",
            "if (!await(tornDown, CLOSE_TIMEOUT_MS)) {",
            "return false",
            "return outputReleased",
        )
        assertFalse("a timeout must leave the queued teardown in place", close.substringAfter("await(").contains("removeCallbacks"))
        val release = body("private fun releaseWindow(): Boolean {", gl)
        assertInOrder(
            release,
            "if (window == EGL14.EGL_NO_SURFACE) return true",
            "val unbound = EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)",
            "if (!unbound) return false",
            "val destroyed = EGL14.eglDestroySurface(display, window)",
            "if (destroyed) window = EGL14.EGL_NO_SURFACE",
            "return destroyed",
        )
        assertInOrder(body("private fun teardown(): Boolean {", gl), "val windowReleased = releaseWindow()", "return windowReleased")
        // A start that timed out inside eglCreateWindowSurface sets nothing more up on what it got.
        val initialize = body("private fun initialize(assets: AssetManager, output: Surface) {", gl)
        assertInOrder(
            initialize,
            "if (abandoned) return",
            "window = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)",
            "require(window != EGL14.EGL_NO_SURFACE, \"EGL window surface\")",
            "if (abandoned) return",
            "require(EGL14.eglMakeCurrent(display, window, window, context), \"EGL make current\")",
        )
        assertFalse("close no longer returns quietly after a timed-out wait", gl.contains("thread.join("))
    }

    @Test fun aFormatChangeInTheLowDelayDrainIsHandledLikeTheRegularOne() {
        val handler = body("private fun onOutputFormatChanged() {")
        assertInOrder(
            handler,
            "activeWindowVideoStats.outputFormatChanges++",
            "outputFormat = videoDecoder!!.outputFormat",
            "checkUpscalerOutputFormat(outputFormat!!)",
        )
        assertTrue("the regular dequeue", source.contains("MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onOutputFormatChanged()"))
        assertInOrder(
            source,
            "if (preferLowerDelays && prefs.framePacing != PreferenceConfiguration.FRAME_PACING_BALANCED) {",
            "MediaCodecUpscalerDrain.newest(",
            "onFormatChanged = ::onOutputFormatChanged,",
        )
        assertFalse("the drain no longer ends at the first status it meets", source.contains("while (idx >= 0)"))
        assertEquals(1, Regex("""checkUpscalerOutputFormat\(outputFormat!!\)""").findAll(source).count())
    }

    @Test fun aDecoderFaultIsNeverCountedAsTheUpscalerFallingBehind() {
        val render = body("private fun renderOutputBuffer(bufferIndex: Int, timestampNs: Long?): Boolean {")
        assertInOrder(
            render,
            "val releasedNs = upscaler.frameReleased(timestampNs ?: System.nanoTime())",
            "videoDecoder!!.releaseOutputBuffer(bufferIndex, releasedNs)",
            "} catch (e: Throwable) {",
            "upscaler.releaseFailed(releasedNs)",
            "throw e",
        )
        val recovery = body("private fun doCodecRecoveryIfRequired(quiescenceFlag: Int): Boolean {")
        for (path in listOf("videoDecoder!!.stop()", "videoDecoder!!.reset()", "videoDecoder!!.release()")) {
            assertInOrder(recovery, path, "upscalers.decoderDetached()", "upscalers.active?.decoderFlushed()")
        }
        assertEquals(
            "the flush, the restart, the reset and the recreate each clear what was owed",
            4,
            Regex("""upscalers\.active\?\.decoderFlushed\(\)""").findAll(recovery).count(),
        )
    }

    @Test fun anUpscalerFallbackRestartIsLoggedAsExpectedNotAsACodecFault() {
        val fallback = body("private fun fallBackToDirect(reason: MediaCodecUpscalerPolicy.Fallback) {")
        assertInOrder(fallback, "if (upscalers.requestFallback(reason)) {", "upscalerFallbackRestart = true")
        val recovery = body("private fun doCodecRecoveryIfRequired(quiescenceFlag: Int): Boolean {")
        assertInOrder(
            recovery,
            "if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESTART) {",
            "if (upscalerFallbackRestart) {",
            "(expected, not a codec fault)",
            "\"Trying to restart decoder after CodecException\"",
            "upscalerFallbackRestart = false",
            "videoDecoder!!.stop()",
        )
    }

    @Test fun theGlUpscalerSamplesThroughTheUnshrunkTransformOrStops() {
        val draw = body("private fun drawFrame() {", gl)
        assertInOrder(
            draw,
            "surfaceTexture.getTransformMatrix(transform)",
            "MediaCodecUpscalerTextureTransform.correct(transform, frameWidth, frameHeight, sampling, samplingAxis)",
            "MediaCodecUpscalerPolicy.Fallback.TEXTURE_TRANSFORM",
            "return",
            "GLES30.glUniformMatrix4fv(firstTransform, 1, false, sampling, 0)",
        )
        assertFalse("the shrunk matrix never reaches a shader", gl.contains("glUniformMatrix4fv(firstTransform, 1, false, transform, 0)"))
        assertTrue(gl.contains("override fun releaseFailed(releasedNs: Long) = frames.withdraw(releasedNs)"))
    }

    @Test fun pyroWaveIsUntouched() {
        val dir = File("src/main/java/com/papi/nova/binding/video")
        for (file in dir.listFiles { f -> f.name.startsWith("PyroWave") }!!) {
            val text = file.readText()
            assertFalse(file.name, text.contains("MediaCodecUpscaler") || text.contains("MediaCodecGlesUpscaler"))
        }
        assertFalse(source.contains("PyroWaveDecoderRenderer"))
    }
}
