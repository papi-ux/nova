package com.papi.nova.binding.video

import kotlin.math.abs
import kotlin.math.floor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SurfaceTexture's transform for a cropped buffer, built the way AOSP builds it, and the upscalers'
 * reading of it (#352): with the edge shrink taken out every frame texel lands on its own buffer texel,
 * an uncropped transform is left alone, and one AOSP's formula does not explain is refused.
 */
class MediaCodecUpscalerTextureTransformTest {
    private companion object {
        const val FLIP_H = 1 // NATIVE_WINDOW_TRANSFORM_FLIP_H
        const val FLIP_V = 2 // NATIVE_WINDOW_TRANSFORM_FLIP_V
        const val ROT_90 = 4 // NATIVE_WINDOW_TRANSFORM_ROT_90
        const val YUV = 1.0f // AOSP's shrink for any format it does not list, YUV included
        const val RGB = 0.5f // AOSP's shrink for the RGB formats it lists
    }

    /** A crop rectangle in buffer rows, top-left origin, right and bottom exclusive, as AOSP's Rect. */
    private data class Crop(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
    }

    private fun multiply(a: FloatArray, b: FloatArray): FloatArray = FloatArray(16).also { out ->
        for (column in 0 until 4) for (row in 0 until 4) {
            var sum = 0f
            for (k in 0 until 4) sum += a[k * 4 + row] * b[column * 4 + k]
            out[column * 4 + row] = sum
        }
    }

    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
    private val flipH = floatArrayOf(-1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 0f, 1f)
    private val flipV = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)
    private val rot90 = floatArrayOf(0f, 1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 0f, 1f)

    /**
     * GLConsumer::computeTransformMatrix, frameworks/native at 4f463a6b1de9198963dc6aff74154a504ba3f8f6
     * libs/gui/GLConsumerUtils.cpp (SurfaceTexture.cpp's is the same), statement for statement, in float.
     * [shrink] is what its switch picks for the buffer's format when filtering, which a SurfaceTexture
     * always does unless [filtering] is turned off.
     */
    private fun aosp(
        bufferWidth: Int,
        bufferHeight: Int,
        crop: Crop?,
        transform: Int = 0,
        shrink: Float = YUV,
        filtering: Boolean = true,
    ): FloatArray {
        var xform = identity
        if (transform and FLIP_H != 0) xform = multiply(xform, flipH)
        if (transform and FLIP_V != 0) xform = multiply(xform, flipV)
        if (transform and ROT_90 != 0) xform = multiply(xform, rot90)
        if (crop != null && crop.width > 0 && crop.height > 0) {
            var tx = 0f
            var ty = 0f
            var sx = 1f
            var sy = 1f
            val shrinkAmount = if (filtering) shrink else 0f
            if (crop.width < bufferWidth) {
                tx = (crop.left.toFloat() + shrinkAmount) / bufferWidth.toFloat()
                sx = (crop.width.toFloat() - (2.0f * shrinkAmount)) / bufferWidth.toFloat()
            }
            if (crop.height < bufferHeight) {
                ty = ((bufferHeight - crop.bottom).toFloat() + shrinkAmount) / bufferHeight.toFloat()
                sy = (crop.height.toFloat() - (2.0f * shrinkAmount)) / bufferHeight.toFloat()
            }
            val cropMatrix = floatArrayOf(sx, 0f, 0f, 0f, 0f, sy, 0f, 0f, 0f, 0f, 1f, 0f, tx, ty, 0f, 1f)
            xform = multiply(cropMatrix, xform)
        }
        return multiply(flipV, xform)
    }

    private fun corrected(matrix: FloatArray, frameWidth: Int, frameHeight: Int): FloatArray? {
        val out = FloatArray(16)
        return if (MediaCodecUpscalerTextureTransform.correct(matrix, frameWidth, frameHeight, out)) out else null
    }

    /** Buffer row read with GL_NEAREST for each frame row centre, frame rows counted from the bottom. */
    private fun rowsRead(matrix: FloatArray, frameHeight: Int, bufferHeight: Int): IntArray = IntArray(frameHeight) { j ->
        val t = (j + 0.5f) / frameHeight
        val v = matrix[1] * 0.5f + matrix[5] * t + matrix[13]
        floor(v * bufferHeight).toInt()
    }

    private fun assertSameMatrix(message: String, expected: FloatArray, actual: FloatArray?) {
        assertTrue("$message: refused", actual != null)
        for (i in 0 until 16) assertEquals("$message [$i]", expected[i].toDouble(), actual!![i].toDouble(), 2e-6)
    }

    @Test fun aospShrinksACroppedYuvBufferAndTheCorrectionPutsEveryRowBack() {
        val crop = Crop(0, 0, 1920, 1080)
        val shrunk = aosp(1920, 1088, crop)
        // As AOSP gives it: rows near a quarter and three quarters are read twice, the outermost never.
        val before = rowsRead(shrunk, 1080, 1088)
        assertEquals(1078, before.distinct().size)
        assertFalse(0 in before)
        assertFalse(1079 in before)

        val fixed = corrected(shrunk, 1920, 1080)
        assertSameMatrix("1080 in 1088", aosp(1920, 1088, crop, shrink = 0f), fixed)
        // Frame row j from the bottom is buffer row 1079 - j: each exactly once, at its centre.
        val after = rowsRead(fixed!!, 1080, 1088)
        assertArrayEquals(IntArray(1080) { 1079 - it }, after)
        for (j in 0 until 1080) {
            val v = fixed[5] * ((j + 0.5f) / 1080) + fixed[13]
            assertEquals(1079 - j + 0.5, v * 1088.0, 1e-3)
        }
    }

    @Test fun anUncroppedTransformIsLeftExactlyAsItIs() {
        for (matrix in listOf(
            aosp(1280, 720, Crop(0, 0, 1280, 720)),
            aosp(1280, 720, null),
            aosp(1280, 720, Crop(0, 0, 1280, 720), transform = FLIP_H or FLIP_V),
        )) {
            assertArrayEquals(matrix, corrected(matrix, 1280, 720), 0f)
        }
        // A buffer cropped in one direction keeps the other as it was.
        val wide = aosp(1920, 1088, Crop(0, 0, 1920, 1080))
        val fixed = corrected(wide, 1920, 1080)!!
        assertEquals(wide[0], fixed[0], 0f)
        assertEquals(wide[12], fixed[12], 0f)
    }

    @Test fun offsetCropsRgbShrinksFlipsAndUnfilteredTransformsAllComeOutUnshrunk() {
        val cases = listOf(
            Triple(1280 to 736, Crop(0, 0, 1280, 720), 1280 to 720),
            Triple(1920 to 1088, Crop(0, 0, 1920, 1080), 1920 to 1080),
            Triple(2560 to 1472, Crop(0, 0, 2560, 1440), 2560 to 1440),
            Triple(1376 to 768, Crop(0, 0, 1366, 768), 1366 to 768),
            Triple(864 to 480, Crop(0, 0, 854, 480), 854 to 480),
            Triple(1312 to 736, Crop(16, 8, 1296, 728), 1280 to 720),
            Triple(3840 to 2176, Crop(0, 0, 3840, 2160), 3840 to 2160),
            Triple(7680 to 4352, Crop(0, 0, 7680, 4320), 7680 to 4320),
        )
        var checked = 0
        for ((buffer, crop, frame) in cases) {
            for (transform in listOf(0, FLIP_H, FLIP_V, FLIP_H or FLIP_V)) {
                for (shrink in listOf(YUV, RGB)) {
                    for (filtering in listOf(true, false)) {
                        val matrix = aosp(buffer.first, buffer.second, crop, transform, shrink, filtering)
                        val ideal = aosp(buffer.first, buffer.second, crop, transform, shrink, filtering = false)
                        assertSameMatrix("$buffer $crop t=$transform s=$shrink f=$filtering", ideal, corrected(matrix, frame.first, frame.second))
                        checked++
                    }
                }
            }
        }
        assertEquals(cases.size * 16, checked)
    }

    @Test fun aRotationIsNotInterpreted() {
        for (transform in listOf(ROT_90, ROT_90 or FLIP_H or FLIP_V)) {
            val rotated = aosp(1088, 1920, Crop(0, 0, 1080, 1920), transform)
            assertEquals(null, corrected(rotated, 1080, 1920))
            assertEquals(null, corrected(rotated, 1920, 1080))
        }
    }

    @Test fun aCropTheFrameSizeDoesNotMatchIsNotInterpreted() {
        val shrunk = aosp(1920, 1088, Crop(0, 0, 1920, 1080))
        for (height in listOf(1079, 1081, 1088)) {
            assertEquals("frame height $height", null, corrected(shrunk, 1920, height))
        }
    }

    @Test fun theMatrixAloneCannotTellAShrunkCropFromATwoRowsSmallerOneSoTheFrameSizeDecides() {
        // A 1080-row crop shrunk by a texel at each end is, to the last float, an unshrunk 1078-row crop
        // one row further in. Only the frame size tells them apart, which is why the renderer checks it
        // against the decoder's output format before any frame is drawn.
        val shrunk = aosp(1920, 1088, Crop(0, 0, 1920, 1080))
        val smaller = aosp(1920, 1088, Crop(0, 1, 1920, 1079), filtering = false)
        assertArrayEquals(smaller, shrunk, 1e-7f)
        assertSameMatrix("read as 1080", aosp(1920, 1088, Crop(0, 0, 1920, 1080), filtering = false), corrected(shrunk, 1920, 1080))
        assertSameMatrix("read as 1078", smaller, corrected(shrunk, 1920, 1078))
    }

    @Test fun aMatrixAospsFormulaCannotProduceIsRefused() {
        val scaled = identity.copyOf().also { it[0] = 0.97f; it[5] = -0.97f; it[13] = 0.985f }
        assertEquals(null, corrected(scaled, 1920, 1080))
        val sheared = aosp(1920, 1088, Crop(0, 0, 1920, 1080)).also { it[4] = 0.01f }
        assertEquals(null, corrected(sheared, 1920, 1080))
        val projected = aosp(1920, 1088, Crop(0, 0, 1920, 1080)).also { it[3] = 0.5f }
        assertEquals(null, corrected(projected, 1920, 1080))
        val outside = aosp(1920, 1088, Crop(0, 0, 1920, 1080)).also { it[13] = 1.5f }
        assertEquals(null, corrected(outside, 1920, 1080))
        assertEquals(null, corrected(FloatArray(16), 1920, 1080))
    }

    @Test fun twoBufferReadingsThatDisagreeAreRefusedNotGuessed() {
        // Scale a third and offset a sixth fit 4 texels in a 6 texel buffer from 0 with a whole shrink, in
        // 9 from 1 with half, and in 12 from 2 with none: the matrix alone cannot say which.
        val ambiguous = identity.copyOf().also {
            it[0] = 1f / 3f
            it[12] = 1f / 6f
            it[5] = -1f
            it[13] = 1f
        }
        assertEquals(null, corrected(ambiguous, 4, 720))
        // One reading alone is taken.
        assertTrue(corrected(identity.copyOf().also { it[0] = 0.5f; it[12] = 0.5f; it[5] = -1f; it[13] = 1f }, 1000, 720) != null)
    }

    @Test fun theCorrectionAllocatesNothingPerFrameAndLeavesItsInputAlone() {
        val matrix = aosp(1920, 1088, Crop(0, 0, 1920, 1080))
        val copy = matrix.copyOf()
        val out = FloatArray(16)
        val axis = DoubleArray(2)
        assertTrue(MediaCodecUpscalerTextureTransform.correct(matrix, 1920, 1080, out, axis))
        assertArrayEquals(copy, matrix, 0f)
        assertTrue(abs(out[5]) > abs(matrix[5]))
    }
}
