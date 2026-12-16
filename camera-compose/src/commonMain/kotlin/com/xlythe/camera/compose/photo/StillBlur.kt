package com.xlythe.camera.compose.photo

import com.xlythe.camera.compose.MediaOrientation
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Blurs the background of a picture behind a segmentation mask, for background blur. A port of
 * camera-view's own.
 *
 * The picture is shrunk to [REDUCED_SHORT_SIDE] pixels across its shorter side, blurred there
 * across and down, and stretched back behind the subject, so the blur is the same share of the
 * picture whatever its size. The mask fades from background to subject between [BACKGROUND_EDGE]
 * and [SUBJECT_EDGE].
 */
internal object StillBlur {
    /** The shorter side of the reduced copy the background is blurred at, in pixels. */
    const val REDUCED_SHORT_SIDE = 96

    /** How many reduced pixels the blur reaches to either side of each one. */
    const val BLUR_RADIUS = 6

    /** Below this confidence a mask sample is background, drawn fully blurred. */
    const val BACKGROUND_EDGE = 0.25f

    /** Above this confidence a mask sample is subject, drawn fully sharp. */
    const val SUBJECT_EDGE = 0.75f

    /**
     * The size of the reduced copy for a picture, as (width, height): [REDUCED_SHORT_SIDE] across
     * the shorter side, in the picture's shape.
     */
    fun reducedSize(width: Int, height: Int): IntArray {
        val shortSide = max(1, min(width, height))
        if (shortSide <= REDUCED_SHORT_SIDE) return intArrayOf(max(1, width), max(1, height))
        val scale = REDUCED_SHORT_SIDE / shortSide.toFloat()
        return intArrayOf(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt()))
    }

    /** Blurs a reduced copy, packed ARGB, across and then down, into a new array. */
    fun blur(argb: IntArray, width: Int, height: Int): IntArray {
        val weights = gaussian(BLUR_RADIUS, BLUR_RADIUS / 2f)
        val across = IntArray(argb.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                across[y * width + x] = weighted(argb, width, height, x, y, 1, 0, weights)
            }
        }
        val out = IntArray(argb.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                out[y * width + x] = weighted(across, width, height, x, y, 0, 1, weights)
            }
        }
        return out
    }

    /** The weighted mean of the pixels along one direction from a pixel, clamped at the edges. */
    private fun weighted(
        argb: IntArray,
        width: Int,
        height: Int,
        x: Int,
        y: Int,
        stepX: Int,
        stepY: Int,
        weights: FloatArray,
    ): Int {
        var r = 0f
        var g = 0f
        var b = 0f
        for (d in -BLUR_RADIUS..BLUR_RADIUS) {
            val nx = (x + d * stepX).coerceIn(0, width - 1)
            val ny = (y + d * stepY).coerceIn(0, height - 1)
            val pixel = argb[ny * width + nx]
            val w = weights[abs(d)]
            r += w * ((pixel shr 16) and 0xFF)
            g += w * ((pixel shr 8) and 0xFF)
            b += w * (pixel and 0xFF)
        }
        return ALPHA or (channel(r) shl 16) or (channel(g) shl 8) or channel(b)
    }

    /**
     * A gaussian's weights from its centre out to [radius], normalised so the centre plus twice
     * every other weight is one, which keeps a blurred picture as bright as it was.
     */
    fun gaussian(radius: Int, sigma: Float): FloatArray {
        val weights = FloatArray(radius + 1)
        var total = 0f
        for (i in 0..radius) {
            // In double, then held to float, as camera-view's Java works it out.
            weights[i] = exp((-(i * i) / (2f * sigma * sigma)).toDouble()).toFloat()
            total += if (i == 0) weights[i] else 2f * weights[i]
        }
        for (i in 0..radius) weights[i] /= total
        return weights
    }

    /**
     * A mask of how confident a segmenter is that each pixel is the subject, from 0 to 1.
     *
     * @param orientation how the stored picture the mask covers turns to be upright: the mask is
     *  of the picture upright, as the segmenter saw it
     */
    class Mask(
        /** Its width, in the upright picture's shape. */
        val width: Int,
        /** Its height, in the upright picture's shape. */
        val height: Int,
        /** Its confidences, row by row. */
        val confidence: FloatArray,
        /** How the stored picture turns to be upright. */
        val orientation: MediaOrientation,
    ) {
        init {
            require(confidence.size >= width * height) { "Too few values for ${width}x$height" }
        }

        /** The confidence at a point of the stored picture, given as a share of each side. */
        fun at(u: Float, v: Float): Float {
            val upright = orientation.toUpright(u, v)
            val x = max(0f, min(width - 1f, upright.x * width - 0.5f))
            val y = max(0f, min(height - 1f, upright.y * height - 0.5f))
            val x0 = x.toInt()
            val y0 = y.toInt()
            val x1 = min(width - 1, x0 + 1)
            val y1 = min(height - 1, y0 + 1)
            val fx = x - x0
            val fy = y - y0
            val top = confidence[y0 * width + x0] * (1 - fx) + confidence[y0 * width + x1] * fx
            val bottom = confidence[y1 * width + x0] * (1 - fx) + confidence[y1 * width + x1] * fx
            return top * (1 - fy) + bottom * fy
        }
    }

    /**
     * Draws rows of the picture over the blurred copy wherever the mask says subject, in place.
     *
     * @param argb the rows, packed ARGB, [width] to a row
     * @param top the first row's place in the picture
     * @param height the picture's height
     * @param blurred the blurred reduced copy, packed ARGB
     */
    fun composite(
        argb: IntArray,
        width: Int,
        top: Int,
        rows: Int,
        height: Int,
        blurred: IntArray,
        blurredWidth: Int,
        blurredHeight: Int,
        mask: Mask,
    ) {
        for (row in 0 until rows) {
            val v = (top + row + 0.5f) / height
            for (x in 0 until width) {
                val u = (x + 0.5f) / width
                val subject = smoothstep(BACKGROUND_EDGE, SUBJECT_EDGE, mask.at(u, v))
                if (subject >= 1f) continue
                val i = row * width + x
                val background = sample(blurred, blurredWidth, blurredHeight, u, v)
                argb[i] = mix(background, argb[i], subject)
            }
        }
    }

    /** The reduced copy at a point, given as a share of each side, between its pixels. */
    private fun sample(argb: IntArray, width: Int, height: Int, u: Float, v: Float): Int {
        val x = max(0f, min(width - 1f, u * width - 0.5f))
        val y = max(0f, min(height - 1f, v * height - 0.5f))
        val x0 = x.toInt()
        val y0 = y.toInt()
        val x1 = min(width - 1, x0 + 1)
        val y1 = min(height - 1, y0 + 1)
        val fx = x - x0
        val fy = y - y0
        val top = mix(argb[y0 * width + x0], argb[y0 * width + x1], fx)
        val bottom = mix(argb[y1 * width + x0], argb[y1 * width + x1], fx)
        return mix(top, bottom, fy)
    }

    /** [from] moved [amount] of the way to [to], channel by channel. */
    fun mix(from: Int, to: Int, amount: Float): Int {
        val r = channel(((from shr 16) and 0xFF) * (1 - amount) + ((to shr 16) and 0xFF) * amount)
        val g = channel(((from shr 8) and 0xFF) * (1 - amount) + ((to shr 8) and 0xFF) * amount)
        val b = channel((from and 0xFF) * (1 - amount) + (to and 0xFF) * amount)
        return (to and ALPHA) or (r shl 16) or (g shl 8) or b
    }

    /** 0 below [edge0], 1 above [edge1], and a smooth curve between. */
    fun smoothstep(edge0: Float, edge1: Float, value: Float): Float {
        val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /** A channel's value, rounded and held to 0 to 255. */
    private fun channel(value: Float): Int = value.roundToInt().coerceIn(0, 255)

    /** A packed pixel's alpha. */
    private const val ALPHA = 0xFF000000.toInt()
}
