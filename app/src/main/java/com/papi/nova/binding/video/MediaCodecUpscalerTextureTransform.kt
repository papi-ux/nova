package com.papi.nova.binding.video

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * The SurfaceTexture transform with its edge shrink taken out, so the upscalers' taps land on the
 * decoder's texel centres (#352).
 *
 * The shaders place every tap in the frame's own coordinates, 0 to 1 across the visible picture, and map
 * it into the decoder's buffer with getTransformMatrix. AOSP builds that matrix as FlipV · Crop · X
 * (frameworks/native at 4f463a6b1de9198963dc6aff74154a504ba3f8f6, computeTransformMatrix in
 * libs/nativedisplay/surfacetexture/SurfaceTexture.cpp and libs/gui/GLConsumerUtils.cpp): X is the
 * buffer's flips and rotation, Crop the crop rectangle in the buffer, and FlipV the last vertical flip
 * from GL's bottom-left origin to the buffer's top-left rows. A SurfaceTexture filters, and with
 * filtering an axis whose crop is smaller than its buffer is also shrunk at each end, by half a texel
 * for the RGB formats AOSP lists and by a whole one for every other format, YUV included:
 *
 *     scale = (crop - 2 shrink) / buffer      offset = (start + shrink) / buffer
 *
 * where start is the crop's left, or for rows the buffer's height less the crop's bottom. With a
 * 1080-row picture in a 1088-row buffer, frame row k then lands up to a texel away from buffer row k:
 * a texel-exact filter repeats two rows and drops the outermost ones.
 *
 * The visible size is the frame's, which the renderer checks against the decoder's output format in
 * every pacing mode. That check is what this rests on: a crop shrunk by a texel at each end and an
 * unshrunk crop two texels smaller, one further in, give the same matrix, and only the size tells them
 * apart. For
 * each axis this solves AOSP's formula for the buffer size and the crop's start with each shrink AOSP
 * uses (1, 1/2, 0), keeps a solution only when both come out whole and the crop fits in the buffer, and
 * writes the axis without the shrink: scale = crop / buffer, offset = start / buffer. Nothing about the
 * buffer is assumed. A matrix with a rotation or anything off its axes, a shrink AOSP does not use, or
 * two solutions that disagree is not interpreted, and the upscaler stops instead of sampling by a guess.
 * An axis the crop does not narrow comes back exactly as it was.
 */
internal object MediaCodecUpscalerTextureTransform {
    /** The shrinks AOSP applies per end: a YUV or unknown format's, an RGB format's, and none. */
    private val SHRINKS = doubleArrayOf(1.0, 0.5, 0.0)

    /** What a float matrix entry may differ from 0 or 1 by and still be that number. */
    private const val ENTRY_TOLERANCE = 1e-5

    /**
     * What a solved buffer size or crop start may differ from a whole texel by: float rounding of the
     * matrix grows with the size, about 2.4e-7 of it, so 8K stays well inside while a near miss does not.
     */
    private fun tolerance(texels: Double) = 1e-3 + 4e-7 * texels

    /** Entries of a column-major 4×4 that a 2D scale-and-offset leaves at 0. */
    private val OFF_AXIS = intArrayOf(1, 2, 3, 4, 6, 7, 8, 9, 11, 14)

    /**
     * Writes [transform] (column-major, as getTransformMatrix gives it) without its shrink into [out],
     * for a picture of [frameWidth] by [frameHeight]. False, leaving [out] undefined, when the matrix is
     * not one AOSP's formula explains. [axis] is two doubles of scratch, so a frame allocates nothing.
     */
    fun correct(
        transform: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        out: FloatArray,
        axis: DoubleArray = DoubleArray(2),
    ): Boolean {
        require(transform.size == 16 && out.size == 16 && axis.size >= 2) { "Invalid transform buffers" }
        require(frameWidth > 0 && frameHeight > 0) { "Invalid frame size" }
        for (i in OFF_AXIS) if (abs(transform[i]) > ENTRY_TOLERANCE) return false
        if (abs(transform[10] - 1f) > ENTRY_TOLERANCE || abs(transform[15] - 1f) > ENTRY_TOLERANCE) return false

        // Columns: s' = m[0] s + m[12] and t' = m[5] t + m[13].
        // Across, FLIP_H mirrors before the crop: s' = sx s + tx, or with it -sx s + sx + tx.
        val across = transform[0].toDouble()
        if (abs(across) <= ENTRY_TOLERANCE) return false
        val flippedAcross = across < 0
        val scaleX = abs(across)
        val offsetX = if (flippedAcross) transform[12] - scaleX else transform[12].toDouble()
        if (!solve(scaleX, offsetX, frameWidth, axis)) return false
        val cleanScaleX = axis[0]
        val cleanOffsetX = axis[1]

        // Down, the last FlipV gives t' = -sy t + 1 - ty, or with FLIP_V first, sy t + 1 - sy - ty.
        val down = transform[5].toDouble()
        if (abs(down) <= ENTRY_TOLERANCE) return false
        val flippedDown = down > 0
        val scaleY = abs(down)
        val offsetY = if (flippedDown) 1.0 - scaleY - transform[13] else 1.0 - transform[13]
        if (!solve(scaleY, offsetY, frameHeight, axis)) return false
        val cleanScaleY = axis[0]
        val cleanOffsetY = axis[1]

        transform.copyInto(out)
        out[0] = (if (flippedAcross) -cleanScaleX else cleanScaleX).toFloat()
        out[12] = (if (flippedAcross) cleanScaleX + cleanOffsetX else cleanOffsetX).toFloat()
        out[5] = (if (flippedDown) cleanScaleY else -cleanScaleY).toFloat()
        out[13] = (if (flippedDown) 1.0 - cleanScaleY - cleanOffsetY else 1.0 - cleanOffsetY).toFloat()
        return true
    }

    /**
     * One axis: from AOSP's [scale] and [offset] for a crop [crop] texels long, the buffer and the crop's
     * start that explain them, written back as the scale and offset without the shrink.
     */
    private fun solve(scale: Double, offset: Double, crop: Int, result: DoubleArray): Boolean {
        var found = false
        var buffer = 0L
        var start = 0L
        for (shrink in SHRINKS) {
            val size = (crop - 2 * shrink) / scale
            val wholeSize = size.roundToLong()
            if (abs(size - wholeSize) > tolerance(size) || wholeSize < crop) continue
            // AOSP leaves an axis the buffer's size untouched, so only no shrink explains it.
            if (wholeSize == crop.toLong() && shrink != 0.0) continue
            val first = offset * wholeSize - shrink
            val wholeFirst = first.roundToLong()
            if (abs(first - wholeFirst) > tolerance(size) || wholeFirst < 0 || wholeFirst + crop > wholeSize) continue
            if (found && (wholeSize != buffer || wholeFirst != start)) return false
            found = true
            buffer = wholeSize
            start = wholeFirst
        }
        if (!found) return false
        result[0] = crop.toDouble() / buffer
        result[1] = start.toDouble() / buffer
        return true
    }
}
