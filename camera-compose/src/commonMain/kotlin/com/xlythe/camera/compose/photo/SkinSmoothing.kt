package com.xlythe.camera.compose.photo

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Smooths the skin of the faces in a picture, for face retouch. A port of camera-view's own.
 *
 * Each face is an ellipse, found by its eyes. Inside it, skin-coloured pixels are blended towards
 * an edge-preserving smoothing of themselves: a guided filter, which flattens the small variations
 * of pores and blemishes and keeps the larger ones of the eyes, brows, lips and the face's own
 * outline. The ellipse's rim and the skin test both fade in, so nothing has a hard edge, and part
 * of the skin's own texture is kept so a face does not look painted.
 */
internal object SkinSmoothing {
    /** How much of the smoothing a face gets, where it is skin and inside the ellipse. */
    const val STRENGTH = 0.75f

    /**
     * How much variation the smoothing keeps, as a variance in values out of 255: a patch
     * varying less than this is flattened, and one varying more, such as an eye, is kept.
     */
    const val FLATTEN_VARIANCE = 180f

    /** The face's half-width, in eye distances. */
    const val HALF_WIDTH = 1.25f

    /** The face's half-height, in eye distances. */
    const val HALF_HEIGHT = 1.7f

    /** How far below the eyes the face's centre is, in eye distances. */
    const val CENTRE_BELOW_EYES = 0.45f

    /** Within this share of the ellipse's size the face gets the smoothing in full. */
    private const val INNER = 0.75f

    /**
     * One face, found by its eyes, in the picture's own pixels.
     *
     * @param down the way down the face, in the picture as stored: 0 for a face the right way up
     *  there, 90 for one whose chin points left, and so on
     */
    class Face(
        /** The point between the eyes, across. */
        val eyesX: Float,
        /** The point between the eyes, down. */
        val eyesY: Float,
        /** The distance between the eyes. */
        val eyeDistance: Float,
        down: Int,
    ) {
        /** The way down the face, in degrees clockwise from the picture's own down. */
        val downDegrees: Int = ((down % 360) + 360) % 360

        /** The centre of the face's ellipse, which is below the eyes, as (x, y). */
        fun centre(): FloatArray {
            val below = CENTRE_BELOW_EYES * eyeDistance
            return when (downDegrees) {
                90 -> floatArrayOf(eyesX - below, eyesY)
                180 -> floatArrayOf(eyesX, eyesY - below)
                270 -> floatArrayOf(eyesX + below, eyesY)
                else -> floatArrayOf(eyesX, eyesY + below)
            }
        }

        /** The ellipse's half-size across and down the picture, as (x, y). */
        fun radii(): FloatArray {
            val across = HALF_WIDTH * eyeDistance
            val down = HALF_HEIGHT * eyeDistance
            return if (downDegrees == 90 || downDegrees == 270) {
                floatArrayOf(down, across)
            } else {
                floatArrayOf(across, down)
            }
        }

        /** The rectangle the ellipse fits in, as (left, top, right, bottom), unclipped. */
        fun bounds(): IntArray {
            val centre = centre()
            val radii = radii()
            return intArrayOf(
                floor(centre[0] - radii[0]).toInt(), floor(centre[1] - radii[1]).toInt(),
                ceil(centre[0] + radii[0]).toInt(), ceil(centre[1] + radii[1]).toInt(),
            )
        }
    }

    /**
     * Smooths one face in a region of a picture, in place.
     *
     * @param argb the region's pixels, packed ARGB, [width] to a row
     * @param left the region's left edge in the picture
     * @param top the region's top edge in the picture
     * @param face the face, in the picture's pixels
     */
    fun smooth(argb: IntArray, width: Int, height: Int, left: Int, top: Int, face: Face) {
        val radius = max(2, (face.eyeDistance / 12f).roundToInt())
        val smoothed = Array(3) { channel ->
            guidedFilter(channelOf(argb, channel), width, height, radius, FLATTEN_VARIANCE)
        }
        val centre = face.centre()
        val radii = face.radii()
        for (y in 0 until height) {
            val dy = (top + y + 0.5f - centre[1]) / radii[1]
            for (x in 0 until width) {
                val dx = (left + x + 0.5f - centre[0]) / radii[0]
                val inside = ellipseWeight(dx * dx + dy * dy)
                if (inside <= 0) continue
                val i = y * width + x
                val pixel = argb[i]
                val amount = STRENGTH * inside * skinWeight(pixel)
                if (amount <= 0) continue
                val r = blend((pixel shr 16) and 0xFF, smoothed[0][i], amount)
                val g = blend((pixel shr 8) and 0xFF, smoothed[1][i], amount)
                val b = blend(pixel and 0xFF, smoothed[2][i], amount)
                argb[i] = (pixel and ALPHA) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * How much a point gets the smoothing, from its squared distance from the ellipse's centre in
     * radii: in full within [INNER], fading to nothing at the rim.
     */
    fun ellipseWeight(squaredDistance: Float): Float {
        val distance = sqrt(squaredDistance.toDouble()).toFloat()
        if (distance <= INNER) return 1f
        if (distance >= 1f) return 0f
        val t = (1f - distance) / (1f - INNER)
        return t * t * (3 - 2 * t)
    }

    /**
     * How much a colour is skin, from 0 to 1, by where it falls in YCbCr: the range skin of every
     * tone falls in, with soft edges so a blush or a shadow is not cut out.
     */
    fun skinWeight(pixel: Int): Float {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        val cb = 128 - 0.168736f * r - 0.331264f * g + 0.5f * b
        val cr = 128 + 0.5f * r - 0.418688f * g - 0.081312f * b
        return band(cb, 77f, 127f, 8f) * band(cr, 133f, 173f, 8f)
    }

    /** 1 inside low to high, fading to 0 over [soft] either side. */
    private fun band(value: Float, low: Float, high: Float, soft: Float): Float {
        if (value in low..high) return 1f
        val outside = if (value < low) low - value else value - high
        return if (outside >= soft) 0f else 1f - outside / soft
    }

    /** One channel of packed ARGB pixels, 0 to 255. */
    private fun channelOf(argb: IntArray, channel: Int): FloatArray {
        val shift = 16 - 8 * channel
        return FloatArray(argb.size) { ((argb[it] shr shift) and 0xFF).toFloat() }
    }

    /**
     * A guided filter of a channel by itself: within each window, the channel is fitted by a
     * straight line through its own values, flattened where the window varies less than
     * [epsilon] and kept where it varies more. He, Sun and Tang, 2010.
     */
    fun guidedFilter(
        values: FloatArray,
        width: Int,
        height: Int,
        radius: Int,
        epsilon: Float,
    ): FloatArray {
        val mean = boxMean(values, width, height, radius)
        val squares = FloatArray(values.size) { values[it] * values[it] }
        val meanOfSquares = boxMean(squares, width, height, radius)
        val a = FloatArray(values.size)
        val b = FloatArray(values.size)
        for (i in values.indices) {
            val variance = max(0f, meanOfSquares[i] - mean[i] * mean[i])
            a[i] = variance / (variance + epsilon)
            b[i] = mean[i] - a[i] * mean[i]
        }
        val meanA = boxMean(a, width, height, radius)
        val meanB = boxMean(b, width, height, radius)
        return FloatArray(values.size) { meanA[it] * values[it] + meanB[it] }
    }

    /** The mean over a square window around each value, shrunk at the edges to what is there. */
    private fun boxMean(values: FloatArray, width: Int, height: Int, radius: Int): FloatArray {
        // Summed tables, in doubles so a large region keeps its precision.
        val table = DoubleArray((width + 1) * (height + 1))
        for (y in 0 until height) {
            var row = 0.0
            for (x in 0 until width) {
                row += values[y * width + x]
                table[(y + 1) * (width + 1) + x + 1] = table[y * (width + 1) + x + 1] + row
            }
        }
        val out = FloatArray(values.size)
        for (y in 0 until height) {
            val y0 = max(0, y - radius)
            val y1 = min(height, y + radius + 1)
            for (x in 0 until width) {
                val x0 = max(0, x - radius)
                val x1 = min(width, x + radius + 1)
                val sum = table[y1 * (width + 1) + x1] - table[y0 * (width + 1) + x1] -
                    table[y1 * (width + 1) + x0] + table[y0 * (width + 1) + x0]
                out[y * width + x] = (sum / ((x1 - x0) * (y1 - y0))).toFloat()
            }
        }
        return out
    }

    /** [original] moved [amount] of the way to [smoothed], rounded and held to 0 to 255. */
    private fun blend(original: Int, smoothed: Float, amount: Float): Int {
        val value = original + (smoothed - original) * amount
        return value.roundToInt().coerceIn(0, 255)
    }

    /** A packed pixel's alpha. */
    private const val ALPHA = 0xFF000000.toInt()
}
