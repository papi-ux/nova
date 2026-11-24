package com.papi.nova.binding.video

import com.papi.nova.nvstream.jni.MoonBridge

/**
 * The numbers the MediaCodec upscaler's shaders are given (#352), kept apart from GL so they can be
 * tested against their sources.
 *
 * FSR 1's are AMD's FsrEasuCon and FsrRcasCon from ffx_fsr1.h
 * (GPUOpen-Effects/FidelityFX-FSR@a21ffb8f6c13233ba336352bdff293894c706575), as the floats the four
 * bit-cast uint4 constants hold; licenses/NOTICE-FSR1.txt has the notice. The float form follows
 * Nightjar's FsrConstants, RamazanKara/nightjar@0659cd2e627e44c5861f287831456cf3ce2d71b9
 * app/src/main/java/com/limelight/binding/video/FsrConstants.java (GPL-3.0, sha256
 * ed6f72e4c926517ede71fa62c442b08a547dec63761547e96d8de0602f27b8b8). SGSR 1's are what Nova's PyroWave
 * renderer pushes to its own sgsr1.frag.
 */
internal object MediaCodecUpscalerConstants {

    /**
     * FsrEasuCon for a frame drawn whole into the output: con0 to con3, four floats each.
     *
     * The viewport is the whole frame: the shaders work in the frame's own coordinates and the texture
     * transform maps them onto the decoder's buffer, crop and padding included, once
     * [MediaCodecUpscalerTextureTransform] has taken out the edge shrink SurfaceTexture adds to a cropped
     * buffer, which would otherwise move texels by up to one.
     */
    fun easu(frameWidth: Int, frameHeight: Int, outputWidth: Int, outputHeight: Int): FloatArray {
        require(frameWidth > 0 && frameHeight > 0 && outputWidth > 0 && outputHeight > 0) { "Invalid EASU size" }
        val scaleX = frameWidth * (1f / outputWidth)
        val scaleY = frameHeight * (1f / outputHeight)
        val inverseX = 1f / frameWidth
        val inverseY = 1f / frameHeight
        return floatArrayOf(
            scaleX, scaleY, 0.5f * scaleX - 0.5f, 0.5f * scaleY - 0.5f,
            inverseX, inverseY, 1f * inverseX, -1f * inverseY,
            -1f * inverseX, 2f * inverseY, 1f * inverseX, 2f * inverseY,
            0f * inverseX, 4f * inverseY, 0f, 0f,
        )
    }

    /**
     * RCAS sharpening, in AMD's unit: stops of reduction from the maximum, 0 being the sharpest.
     * Nova uses one stop, the strength Nightjar's default of 50 % gives.
     */
    const val RCAS_SHARPNESS_STOPS = 1.0f

    /** FsrRcasCon's con.x: the lobe's linear scale for a sharpness in stops. */
    fun rcas(stops: Float = RCAS_SHARPNESS_STOPS): Float {
        require(stops >= 0f) { "Invalid RCAS sharpness" }
        return Math.pow(2.0, -stops.toDouble()).toFloat()
    }

    /** SGSR 1's viewport_info: 1 / width, 1 / height, width, height of the frame. */
    fun sgsrViewport(frameWidth: Int, frameHeight: Int): FloatArray {
        require(frameWidth > 0 && frameHeight > 0) { "Invalid SGSR size" }
        return floatArrayOf(1f / frameWidth, 1f / frameHeight, frameWidth.toFloat(), frameHeight.toFloat())
    }

    /** Qualcomm's default edge sharpness, the value Nova's PyroWave renderer pushes (k_sgsr_edge_sharpness). */
    const val SGSR_EDGE_SHARPNESS = 2.0f

    /**
     * The luma coefficients of the colour space this session asked the host for. SGSR 1 finds edges on
     * luma, as Nova's PyroWave shader does on its luma plane; a MediaCodec frame is sampled as RGB, so
     * luma is computed from it with these Kr, Kg and Kb. The RGB itself comes from the GPU driver's
     * conversion of the external texture, whose matrix and range the driver chooses from the buffer's
     * metadata: it is not guaranteed to use these coefficients, and edge finding tolerates the difference.
     */
    fun lumaWeights(colorSpace: Int): FloatArray = when (colorSpace) {
        MoonBridge.COLORSPACE_REC_601 -> floatArrayOf(0.299f, 0.587f, 0.114f)
        MoonBridge.COLORSPACE_REC_2020 -> floatArrayOf(0.2627f, 0.678f, 0.0593f)
        else -> floatArrayOf(0.2126f, 0.7152f, 0.0722f)
    }
}
