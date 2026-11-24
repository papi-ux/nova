package com.papi.nova.binding.video

import android.content.res.AssetManager
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Surface
import com.papi.nova.LimeLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Draws MediaCodec frames into the stream's surface through FSR 1 or SGSR 1, on GLES 3 (#352).
 *
 * The decoder writes into [inputSurface], the surface of a SurfaceTexture this owns. Each frame the
 * texture picks up is drawn into the stream's own surface through an EGL window surface the size of
 * the output: FSR 1 as EASU into an output-size texture and RCAS from it, SGSR 1 in one pass. Every GL
 * and EGL call happens on this object's own thread. A frame is drawn as soon as the texture has one
 * and the previous draw has completed, which a fence tells, so GPU work never queues up behind the
 * stream; a newer frame replaces one still waiting, and [MediaCodecUpscalerHealth] counts it.
 *
 * Nothing here throws at the decoder. A failure is recorded as [failure] for the decoder to act on,
 * through [MediaCodecUpscalerRoute], which restarts it onto the stream's surface.
 *
 * Adapted from Nightjar's GlesUpscaler, RamazanKara/nightjar@0659cd2e627e44c5861f287831456cf3ce2d71b9
 * app/src/main/java/com/limelight/binding/video/GlesUpscaler.java (GPL-3.0, sha256
 * b3a30d7322aecffb03f06038ee0cef4826c95fda1c5d64f4d4892c3ac55fbbd2): the thread, the fence-polled
 * completion and the frame timestamps are its design. Nova draws only 8-bit SDR into a buffer Game
 * sized to the output, leaves out Nightjar's packed 4:4:4, bilinear and HDR paths, bounds the start,
 * gives up the stream's surface before it is destroyed ([detachOutput]), and does not let a failure
 * draw another frame.
 */
internal class MediaCodecGlesUpscaler private constructor(
    private val mode: MediaCodecUpscalerPolicy.Mode,
    private val frameWidth: Int,
    private val frameHeight: Int,
    private val outputWidth: Int,
    private val outputHeight: Int,
    private val lumaWeights: FloatArray,
    private val health: MediaCodecUpscalerHealth,
    private val requirePresentationTime: Boolean,
) : MediaCodecUpscalerRoute.Upscaler<Surface>, SurfaceTexture.OnFrameAvailableListener {

    private val thread = HandlerThread("Video - Upscaler", Process.THREAD_PRIORITY_URGENT_DISPLAY)
    private lateinit var handler: Handler
    private val frames = MediaCodecUpscalerFrames()
    private val frame = MediaCodecUpscalerFrames.Frame()
    private val transform = FloatArray(16)

    /** [transform] without SurfaceTexture's edge shrink, what the shaders are given. */
    private val sampling = FloatArray(16)
    private val samplingAxis = DoubleArray(2)
    private val scratch = IntArray(2)
    private val pollCompletion = Runnable { pollCompletion() }

    // Owned by the upscaler thread.
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglInitialized = false
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var presentationTime = false
    private var texture: SurfaceTexture? = null
    private var sourceTexture = 0
    private var intermediateTexture = 0
    private var framebuffer = 0
    private var firstProgram = 0
    private var firstTransform = -1
    private var sharpenProgram = 0
    private var fence = 0L
    private var pendingSuperseded = 0
    private var frameAvailable = false

    @Volatile private var input: Surface? = null

    @Volatile private var workStartNs = 0L

    @Volatile private var started = false

    @Volatile private var abandoned = false

    @Volatile private var detached = false

    @Volatile private var closed = false

    @Volatile private var closeRequested = false

    /** Counted down when the teardown has run, whatever it found. */
    private val tornDown = CountDownLatch(1)

    /** Set by the teardown: the EGL window on the stream's surface is gone, or was never made. */
    @Volatile private var outputReleased = false

    override val inputSurface: Surface
        get() = checkNotNull(input) { "The upscaler has no input surface" }

    override val failure: MediaCodecUpscalerPolicy.Fallback?
        get() = health.failure

    /**
     * The running estimate, in milliseconds, of the time from the decoder handing a frame over to the
     * GPU completing its upscaled draw; -1 before the first. See [MediaCodecUpscalerHealth.handoverToGpuDoneMs].
     */
    val handoverToGpuDoneMs: Float
        get() = health.handoverToGpuDoneMs

    val framesDrawn: Long
        get() = health.framesDrawn

    val framesSuperseded: Long
        get() = health.framesSuperseded

    override fun frameReleased(targetNs: Long): Long = frames.release(System.nanoTime(), targetNs)

    override fun releaseFailed(releasedNs: Long) = frames.withdraw(releasedNs)

    override fun decoderFlushed() = frames.discardPending()

    override fun checkHealth(nowNs: Long) {
        if (closed || detached || health.failure != null) return
        val start = workStartNs
        if (start != 0L) health.checkStall(nowNs - start)
        val oldest = frames.oldestPendingNs()
        if (oldest != 0L) health.checkStall(nowNs - oldest)
    }

    private fun start(assets: AssetManager, output: Surface) {
        thread.start()
        handler = Handler(thread.looper)
        started = true
        val ready = CountDownLatch(1)
        handler.post {
            try {
                initialize(assets, output)
            } catch (e: ShaderFailure) {
                fail(MediaCodecUpscalerPolicy.Fallback.SHADER_FAILED, e.message)
            } catch (e: Exception) {
                fail(MediaCodecUpscalerPolicy.Fallback.INIT_FAILED, e.toString())
            } finally {
                ready.countDown()
            }
        }
        if (!await(ready, INIT_TIMEOUT_MS)) {
            // Whatever it is stuck in, it must not take the stream's surface afterwards.
            abandoned = true
            fail(MediaCodecUpscalerPolicy.Fallback.INIT_TIMEOUT, "no answer in $INIT_TIMEOUT_MS ms")
        }
    }

    private fun initialize(assets: AssetManager, output: Surface) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        require(display != EGL14.EGL_NO_DISPLAY, "EGL display")
        require(EGL14.eglInitialize(display, scratch, 0, scratch, 1), "EGL initialize")
        eglInitialized = true
        presentationTime = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty()
            .contains("EGL_ANDROID_presentation_time")
        if (requirePresentationTime && !presentationTime) return unsupported("EGL presentation time for source-time pacing")

        val config = chooseConfig() ?: return unsupported("an 8-bit RGB GLES 3 window config")
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        require(context != EGL14.EGL_NO_CONTEXT, "GLES 3 context")
        if (abandoned) return
        window = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)
        require(window != EGL14.EGL_NO_SURFACE, "EGL window surface")
        // A start that timed out may have been waiting inside that call. What it got is released by the
        // queued teardown, which close() waits for; nothing more is set up on it.
        if (abandoned) return
        require(EGL14.eglMakeCurrent(display, window, window, context), "EGL make current")

        val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
        if (!extensions.contains("GL_OES_EGL_image_external_essl3")) {
            return unsupported("GL_OES_EGL_image_external_essl3")
        }
        // A swap that waits for the panel would hold the next frame back; the compositor drops
        // whatever it does not show, as it does for frames the decoder releases directly.
        if (!EGL14.eglSwapInterval(display, 0)) LimeLog.warning("MediaCodec upscaler: swap interval 0 refused")

        querySurfaceSize()
        if (scratch[0] != outputWidth || scratch[1] != outputHeight ||
            scratch[0] <= frameWidth || scratch[1] <= frameHeight
        ) {
            fail(
                MediaCodecUpscalerPolicy.Fallback.SURFACE_SIZE,
                "window ${scratch[0]}x${scratch[1]}, asked for ${outputWidth}x$outputHeight from ${frameWidth}x$frameHeight",
            )
            return
        }

        val vertex = shaderSource(assets, VERTEX_SHADER)
        if (mode == MediaCodecUpscalerPolicy.Mode.FSR1) {
            firstProgram = program(vertex, shaderSource(assets, EASU_SHADER))
            GLES30.glUseProgram(firstProgram)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(firstProgram, "source"), 0)
            val constants = MediaCodecUpscalerConstants.easu(frameWidth, frameHeight, outputWidth, outputHeight)
            for (i in 0 until 4) {
                GLES30.glUniform4fv(GLES30.glGetUniformLocation(firstProgram, "con$i"), 1, constants, i * 4)
            }
            sharpenProgram = program(vertex, shaderSource(assets, RCAS_SHADER))
            GLES30.glUseProgram(sharpenProgram)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(sharpenProgram, "source"), 0)
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(sharpenProgram, "sharpness"),
                MediaCodecUpscalerConstants.rcas(),
            )

            GLES30.glGenTextures(1, scratch, 0)
            intermediateTexture = scratch[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, intermediateTexture)
            textureParameters(GLES30.GL_TEXTURE_2D, GLES30.GL_NEAREST)
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, outputWidth, outputHeight)
            GLES30.glGenFramebuffers(1, scratch, 0)
            framebuffer = scratch[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, intermediateTexture, 0,
            )
            require(
                GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE,
                "EASU framebuffer",
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        } else {
            firstProgram = program(vertex, shaderSource(assets, SGSR_SHADER))
            GLES30.glUseProgram(firstProgram)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(firstProgram, "source"), 0)
            GLES30.glUniform4fv(
                GLES30.glGetUniformLocation(firstProgram, "viewportInfo"), 1,
                MediaCodecUpscalerConstants.sgsrViewport(frameWidth, frameHeight), 0,
            )
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(firstProgram, "edgeSharpness"),
                MediaCodecUpscalerConstants.SGSR_EDGE_SHARPNESS,
            )
            GLES30.glUniform3fv(GLES30.glGetUniformLocation(firstProgram, "lumaWeights"), 1, lumaWeights, 0)
        }
        firstTransform = GLES30.glGetUniformLocation(firstProgram, "textureTransform")

        // EASU reads texel centres only; SGSR's base colour is a bilinear sample between them.
        GLES30.glGenTextures(1, scratch, 0)
        sourceTexture = scratch[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, sourceTexture)
        textureParameters(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            if (mode == MediaCodecUpscalerPolicy.Mode.FSR1) GLES30.GL_NEAREST else GLES30.GL_LINEAR,
        )
        val surfaceTexture = SurfaceTexture(sourceTexture)
        surfaceTexture.setDefaultBufferSize(frameWidth, frameHeight)
        surfaceTexture.setOnFrameAvailableListener(this, handler)
        texture = surfaceTexture
        input = Surface(surfaceTexture)

        GLES30.glDisable(GLES30.GL_DITHER)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        val error = GLES30.glGetError()
        require(error == GLES30.GL_NO_ERROR, "GLES setup (0x${Integer.toHexString(error)})")
        LimeLog.info(
            "MediaCodec upscaler: ${mode.label} ready, ${frameWidth}x$frameHeight into ${outputWidth}x$outputHeight" +
                (if (presentationTime) "" else ", without presentation times"),
        )
    }

    private fun chooseConfig(): EGLConfig? {
        val attributes = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(32)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, configs.size, count, 0)) return null
        // Bigger colour buffers sort first; this path writes 8-bit SDR and nothing else.
        return configs.take(count[0]).filterNotNull().firstOrNull { config ->
            listOf(EGL14.EGL_RED_SIZE, EGL14.EGL_GREEN_SIZE, EGL14.EGL_BLUE_SIZE).all { channel ->
                EGL14.eglGetConfigAttrib(display, config, channel, scratch, 0) && scratch[0] == 8
            }
        }
    }

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture) {
        if (closed || detached || health.failure != null) return
        frameAvailable = true
        try {
            handler.removeCallbacks(pollCompletion)
            pollCompletion()
            if (fence != 0L || !frameAvailable || health.failure != null) return
            drawFrame()
        } catch (e: RuntimeException) {
            fail(MediaCodecUpscalerPolicy.Fallback.GPU_ERROR, e.toString())
        }
    }

    private fun drawFrame() {
        try {
            frameAvailable = false
            val surfaceTexture = texture ?: return
            surfaceTexture.updateTexImage()
            if (!frames.consume(surfaceTexture.timestamp, frame)) return
            workStartNs = frame.releasedNs
            pendingSuperseded = frame.superseded

            querySurfaceSize()
            if (scratch[0] != outputWidth || scratch[1] != outputHeight) {
                fail(
                    MediaCodecUpscalerPolicy.Fallback.SURFACE_CHANGED,
                    "window ${scratch[0]}x${scratch[1]}, built for ${outputWidth}x$outputHeight",
                )
                return
            }

            surfaceTexture.getTransformMatrix(transform)
            // The filters read texel centres: take out the edge shrink SurfaceTexture adds to a cropped
            // buffer, or stop if the matrix is not one AOSP's formula explains.
            if (!MediaCodecUpscalerTextureTransform.correct(transform, frameWidth, frameHeight, sampling, samplingAxis)) {
                fail(
                    MediaCodecUpscalerPolicy.Fallback.TEXTURE_TRANSFORM,
                    "texture transform [${transform.joinToString(", ")}] for ${frameWidth}x$frameHeight",
                )
                return
            }
            GLES30.glViewport(0, 0, outputWidth, outputHeight)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, sourceTexture)
            GLES30.glUseProgram(firstProgram)
            GLES30.glUniformMatrix4fv(firstTransform, 1, false, sampling, 0)
            if (mode == MediaCodecUpscalerPolicy.Mode.FSR1) {
                // EASU writes the texture RCAS read last frame: unbind it, so no driver sees a loop.
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glUseProgram(sharpenProgram)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, intermediateTexture)
            }
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            val error = GLES30.glGetError()
            require(error == GLES30.GL_NO_ERROR, "upscaling draw (0x${Integer.toHexString(error)})")

            fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
            require(fence != 0L, "GPU completion fence")
            if (presentationTime && frame.targetNs > 0) {
                val accepted = EGLExt.eglPresentationTimeANDROID(display, window, frame.targetNs)
                if (requirePresentationTime && !accepted) return unsupported("a source-time presentation timestamp")
            }
            require(
                EGL14.eglSwapBuffers(display, window),
                "EGL swap (0x${Integer.toHexString(EGL14.eglGetError())})",
            )
            pollCompletion()
        } catch (e: RuntimeException) {
            fail(MediaCodecUpscalerPolicy.Fallback.GPU_ERROR, e.toString())
        }
    }

    private fun pollCompletion() {
        if (closed || detached || fence == 0L || health.failure != null) return
        val status = GLES30.glClientWaitSync(fence, 0, 0)
        val nowNs = System.nanoTime()
        val elapsedNs = nowNs - workStartNs
        when (status) {
            GLES30.GL_ALREADY_SIGNALED, GLES30.GL_CONDITION_SATISFIED -> {
                GLES30.glDeleteSync(fence)
                fence = 0L
                workStartNs = 0L
                // From the decoder's hand-over to the GPU completing the draw: the hand-over, any wait
                // behind the previous draw, the draw, the swap call, GPU queueing and up to one polling
                // interval. Not the pass's GPU time alone, and not a scanout or end-to-end latency.
                health.recordFrame(elapsedNs, pendingSuperseded, nowNs)
                // Pick up the newest waiting frame only once the last draw has completed.
                if (frameAvailable && health.failure == null) drawFrame()
            }
            GLES30.GL_WAIT_FAILED -> fail(MediaCodecUpscalerPolicy.Fallback.GPU_ERROR, "fence wait failed")
            else -> {
                health.checkStall(elapsedNs)
                if (health.failure == null) handler.postDelayed(pollCompletion, 1)
            }
        }
    }

    override fun detachOutput() {
        if (!started || detached || closed) return
        detached = true
        val done = CountDownLatch(1)
        var released = false
        if (!handler.post {
                try {
                    released = releaseWindow()
                } finally {
                    done.countDown()
                }
            }
        ) {
            return
        }
        // The stream is ending; this only lets go early. close() is what confirms the release.
        if (!await(done, DETACH_TIMEOUT_MS) || !released) {
            LimeLog.warning("MediaCodec upscaler: window surface release not confirmed in $DETACH_TIMEOUT_MS ms")
        }
    }

    /**
     * Tears everything down on the upscaler's thread, after whatever it is doing, and waits up to
     * [CLOSE_TIMEOUT_MS]. True only once that teardown has run and the EGL window on the stream's surface
     * is destroyed or was never made; no window can be made after it, because only the start makes one
     * and it runs first on the same thread. A timeout returns false and leaves the teardown queued, to run
     * whenever the thread is free; a later call waits for it again.
     */
    override fun close(): Boolean {
        if (!started) return true // Its thread never ran, so it never touched the stream's surface.
        closed = true
        if (!closeRequested) {
            closeRequested = true
            val posted = handler.post {
                handler.removeCallbacksAndMessages(null)
                try {
                    outputReleased = teardown()
                } finally {
                    tornDown.countDown()
                    thread.quit()
                }
            }
            if (!posted) LimeLog.warning("MediaCodec upscaler: its thread took no teardown")
        }
        if (!await(tornDown, CLOSE_TIMEOUT_MS)) {
            LimeLog.warning("MediaCodec upscaler: teardown not finished in $CLOSE_TIMEOUT_MS ms; the stream surface is not released")
            return false
        }
        if (!outputReleased) LimeLog.warning("MediaCodec upscaler: its window surface on the stream surface could not be destroyed")
        return outputReleased
    }

    /**
     * On the upscaler thread: stops drawing into the stream's surface and disconnects from it. True when
     * no EGL window is left on it: none was made, or this unbound and destroyed it.
     */
    private fun releaseWindow(): Boolean {
        handler.removeCallbacks(pollCompletion)
        if (window == EGL14.EGL_NO_SURFACE) return true
        if (fence != 0L) {
            GLES30.glDeleteSync(fence)
            fence = 0L
        }
        workStartNs = 0L
        // A window still current is only destroyed, and disconnected, once it is no longer current.
        val unbound = EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        // Destroying a still-current window can defer its release. Keep its handle and report
        // failure until unbinding succeeds, so a later close cannot mistake NO_SURFACE for proof.
        if (!unbound) return false
        val destroyed = EGL14.eglDestroySurface(display, window)
        if (destroyed) window = EGL14.EGL_NO_SURFACE
        return destroyed
    }

    /**
     * On the upscaler thread, after the decoder has stopped writing into the texture. True when the
     * stream's surface is positively released.
     */
    private fun teardown(): Boolean {
        input?.release()
        input = null
        texture?.setOnFrameAvailableListener(null)
        // While the context is current, this also deletes the GL texture; otherwise the context does.
        texture?.release()
        texture = null
        val windowReleased = releaseWindow()
        if (display != EGL14.EGL_NO_DISPLAY) {
            // The context owns the programs, textures and framebuffer.
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            context = EGL14.EGL_NO_CONTEXT
            EGL14.eglReleaseThread()
            if (eglInitialized) EGL14.eglTerminate(display)
            display = EGL14.EGL_NO_DISPLAY
        }
        return windowReleased
    }

    private fun querySurfaceSize() {
        require(EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, scratch, 0), "EGL width")
        require(EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, scratch, 1), "EGL height")
    }

    private fun unsupported(what: String) {
        fail(MediaCodecUpscalerPolicy.Fallback.UNSUPPORTED, "no $what")
    }

    private fun fail(reason: MediaCodecUpscalerPolicy.Fallback, detail: String?) {
        if (health.fail(reason)) LimeLog.warning("MediaCodec upscaler stopped: $reason${detail?.let { ", $it" } ?: ""}")
    }

    private class ShaderFailure(message: String) : RuntimeException(message)

    companion object {
        private const val INIT_TIMEOUT_MS = 3000L
        private const val DETACH_TIMEOUT_MS = 500L
        private const val CLOSE_TIMEOUT_MS = 2000L

        /** The shaders, under assets/. */
        const val SHADER_DIRECTORY = "upscaling"
        const val VERTEX_SHADER = "upscale.vert"
        const val EASU_SHADER = "easu.frag"
        const val RCAS_SHADER = "rcas.frag"
        const val SGSR_SHADER = "sgsr1.frag"

        /**
         * Builds one for an eligible decision and waits, boundedly, for its thread to say whether it
         * can draw. A failed one has [failure] set and must still be closed.
         */
        fun create(
            assets: AssetManager,
            output: Surface,
            decision: MediaCodecUpscalerPolicy.Decision,
            colorSpace: Int,
            health: MediaCodecUpscalerHealth,
            requirePresentationTime: Boolean,
        ): MediaCodecGlesUpscaler {
            val upscaler = MediaCodecGlesUpscaler(
                decision.mode,
                decision.frameWidth,
                decision.frameHeight,
                decision.bufferWidth,
                decision.bufferHeight,
                MediaCodecUpscalerConstants.lumaWeights(colorSpace),
                health,
                requirePresentationTime,
            )
            upscaler.start(assets, output)
            return upscaler
        }

        private fun shaderSource(assets: AssetManager, name: String): String =
            assets.open("$SHADER_DIRECTORY/$name").use { it.readBytes().toString(Charsets.UTF_8) }

        private fun textureParameters(target: Int, filter: Int) {
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, filter)
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, filter)
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }

        private fun shader(type: Int, source: String): Int {
            val shader = GLES30.glCreateShader(type)
            GLES30.glShaderSource(shader, source)
            GLES30.glCompileShader(shader)
            val status = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES30.glGetShaderInfoLog(shader)
                GLES30.glDeleteShader(shader)
                throw ShaderFailure("compile: $log")
            }
            return shader
        }

        private fun program(vertexSource: String, fragmentSource: String): Int {
            val vertex = shader(GLES30.GL_VERTEX_SHADER, vertexSource)
            var fragment = 0
            var program = 0
            try {
                fragment = shader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
                program = GLES30.glCreateProgram()
                GLES30.glAttachShader(program, vertex)
                GLES30.glAttachShader(program, fragment)
                GLES30.glLinkProgram(program)
                val status = IntArray(1)
                GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
                if (status[0] == 0) throw ShaderFailure("link: ${GLES30.glGetProgramInfoLog(program)}")
                return program
            } catch (e: RuntimeException) {
                if (program != 0) GLES30.glDeleteProgram(program)
                throw e
            } finally {
                GLES30.glDeleteShader(vertex)
                if (fragment != 0) GLES30.glDeleteShader(fragment)
            }
        }

        private fun require(success: Boolean, operation: String) {
            if (!success) throw IllegalStateException("$operation failed")
        }

        private fun await(latch: CountDownLatch, timeoutMs: Long): Boolean {
            var interrupted = false
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            try {
                while (true) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) return latch.count == 0L
                    try {
                        return latch.await(remaining, TimeUnit.NANOSECONDS)
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
    }
}
