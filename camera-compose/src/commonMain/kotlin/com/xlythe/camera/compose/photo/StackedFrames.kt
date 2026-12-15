package com.xlythe.camera.compose.photo

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lines several pictures of one scene up and averages them, for the photo modes taken as a burst:
 * night, HDR and auto. A port of camera-view's own, so a mode's pictures come out the same on
 * every platform.
 *
 * Averaging frames cuts the noise by the square root of their number, which is what lets a dark
 * scene be brightened without the grain coming up with it. The hand moves between frames, so each
 * is first lined up with the sharpest, by a translation found on reduced grey copies and then
 * refined on a full-size crop. Anything that moved on its own, such as a passer-by, differs from
 * the reference there, and those pixels are left to the reference rather than smeared.
 *
 * Everything here works on packed ARGB pixels and plain arrays.
 */
internal object StackedFrames {
    /** The longest side of the reduced grey copies frames are lined up on, in pixels. */
    const val ALIGN_SIDE = 512

    /** How far a frame may have moved from the reference, in reduced pixels, and be lined up. */
    const val MAX_SHIFT = 32

    /**
     * The side of the full-size crop a shift is refined on, in pixels. Large enough to hold
     * detail to line up, small enough to search quickly.
     */
    const val REFINE_SIDE = 384

    /**
     * Below this difference between a frame's local brightness and the reference's, out of 255,
     * the frame's pixel counts in full. Local means of 3x3 pixels are compared, so the sensor's
     * own noise, which is uncorrelated from pixel to pixel, rarely reaches it.
     */
    const val AGREE = 8

    /** At or above this difference, the frame's pixel is left out as something that moved. */
    const val DISAGREE = 24

    /** The weight a frame's pixel counts for in full; the reference always counts for this. */
    const val FULL_WEIGHT = 16

    /** A grey copy of a picture, one byte-sized value per pixel. */
    class Luma(
        /** Its width in pixels. */
        val width: Int,
        /** Its height in pixels. */
        val height: Int,
        /** Its values, 0 to 255, row by row. */
        val values: IntArray,
    ) {
        init {
            require(values.size >= width * height) { "Too few values for ${width}x$height" }
        }

        /** The value at a pixel, which has to be inside. */
        fun at(x: Int, y: Int): Int = values[y * width + x]
    }

    /** The brightness of a packed ARGB pixel, 0 to 255, weighted as the eye weights colour. */
    fun luma(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (77 * r + 150 * g + 29 * b) shr 8
    }

    /** The grey copy of packed ARGB pixels. */
    fun luma(argb: IntArray, width: Int, height: Int): Luma =
        Luma(width, height, IntArray(width * height) { luma(argb[it]) })

    /** A copy half the size each way, each pixel the mean of the four it covers. */
    fun half(luma: Luma): Luma {
        val width = max(1, luma.width / 2)
        val height = max(1, luma.height / 2)
        val values = IntArray(width * height)
        for (y in 0 until height) {
            val y0 = min(luma.height - 1, 2 * y)
            val y1 = min(luma.height - 1, 2 * y + 1)
            for (x in 0 until width) {
                val x0 = min(luma.width - 1, 2 * x)
                val x1 = min(luma.width - 1, 2 * x + 1)
                values[y * width + x] = (luma.at(x0, y0) + luma.at(x1, y0) + luma.at(x0, y1) +
                    luma.at(x1, y1) + 2) / 4
            }
        }
        return Luma(width, height, values)
    }

    /**
     * How much fine detail a picture holds: the mean squared difference between neighbours. A
     * frame the hand shook during is softer, and scores lower.
     */
    fun sharpness(luma: Luma): Double {
        var sum = 0L
        var count = 0L
        for (y in 0 until luma.height - 1) {
            for (x in 0 until luma.width - 1) {
                val here = luma.at(x, y)
                val across = luma.at(x + 1, y) - here
                val down = luma.at(x, y + 1) - here
                sum += across * across + down * down
                count++
            }
        }
        return if (count == 0L) 0.0 else sum / count.toDouble()
    }

    /** The index of the sharpest of the copies, which the others are lined up with. */
    fun sharpest(frames: List<Luma>): Int {
        var best = 0
        var bestScore = -1.0
        for (i in frames.indices) {
            val score = sharpness(frames[i])
            if (score > bestScore) {
                bestScore = score
                best = i
            }
        }
        return best
    }

    /**
     * How far a frame has moved from the reference, as the (dx, dy) for which the frame's pixel
     * at (x + dx, y + dy) shows what the reference's at (x, y) does. Searched coarse to fine,
     * over halved copies, so a large shift costs little more than a small one.
     *
     * @param maxShift how far to look, in the copies' pixels
     */
    fun shift(reference: Luma, frame: Luma, maxShift: Int): IntArray {
        require(reference.width == frame.width && reference.height == frame.height) {
            "Frames of different sizes cannot be lined up"
        }
        if (maxShift <= 2 || min(reference.width, reference.height) < 32) {
            return search(reference, frame, 0, 0, max(0, maxShift), 1)
        }
        val coarse = shift(half(reference), half(frame), maxShift / 2)
        return search(reference, frame, 2 * coarse[0], 2 * coarse[1], 2, 1)
    }

    /**
     * The shift within [range] of a guess for which the two copies differ least, comparing the
     * reference with the frame moved by the offset plus the shift. Ties go to the smaller shift,
     * so a featureless scene stays where it is.
     *
     * @param step how many pixels apart the compared pixels are, to search faster
     */
    fun search(
        reference: Luma,
        frame: Luma,
        offsetX: Int,
        offsetY: Int,
        range: Int,
        step: Int,
    ): IntArray {
        var bestX = offsetX
        var bestY = offsetY
        var bestCost = Double.MAX_VALUE
        var bestDistance = Int.MAX_VALUE
        for (dy in -range..range) {
            for (dx in -range..range) {
                val cost = difference(reference, frame, offsetX + dx, offsetY + dy, step)
                val distance = abs(offsetX + dx) + abs(offsetY + dy)
                if (cost < bestCost - 1e-9 ||
                    (abs(cost - bestCost) <= 1e-9 && distance < bestDistance)) {
                    bestCost = cost
                    bestDistance = distance
                    bestX = offsetX + dx
                    bestY = offsetY + dy
                }
            }
        }
        return intArrayOf(bestX, bestY)
    }

    /**
     * The mean absolute difference between the reference and the frame moved by (dx, dy), over
     * the part they share, or the largest difference there is when they share too little to say.
     */
    fun difference(reference: Luma, frame: Luma, dx: Int, dy: Int, step: Int): Double {
        val x0 = max(0, -dx)
        val y0 = max(0, -dy)
        val x1 = min(reference.width, frame.width - dx)
        val y1 = min(reference.height, frame.height - dy)
        // A quarter of the picture each way at least, or a shift to the edge wins on a sliver.
        if (x1 - x0 < reference.width / 2 || y1 - y0 < reference.height / 2) return 255.0
        var sum = 0L
        var count = 0L
        var y = y0
        while (y < y1) {
            val referenceRow = y * reference.width
            val frameRow = (y + dy) * frame.width + dx
            var x = x0
            while (x < x1) {
                sum += abs(reference.values[referenceRow + x] - frame.values[frameRow + x])
                count++
                x += step
            }
            y += step
        }
        return if (count == 0L) 255.0 else sum / count.toDouble()
    }

    /**
     * Where to refine a shift on the full-size pictures: a [REFINE_SIDE] square around the
     * reduced copy's most detailed block, in full-size pixels, as (left, top, width, height).
     *
     * @param scale how many full-size pixels each reduced one stands for
     */
    fun refineRegion(reduced: Luma, scale: Float, fullWidth: Int, fullHeight: Int): IntArray {
        val side = min(REFINE_SIDE, min(fullWidth, fullHeight))
        val block = max(2, (side / scale).roundToInt())
        var bestX = (reduced.width - block) / 2
        var bestY = (reduced.height - block) / 2
        var bestScore = -1.0
        val stride = max(1, block / 2)
        var top = 0
        while (top + block <= reduced.height) {
            var left = 0
            while (left + block <= reduced.width) {
                val score = blockSharpness(reduced, left, top, block)
                if (score > bestScore) {
                    bestScore = score
                    bestX = left
                    bestY = top
                }
                left += stride
            }
            top += stride
        }
        val left = (bestX * scale).roundToInt().coerceIn(0, fullWidth - side)
        val regionTop = (bestY * scale).roundToInt().coerceIn(0, fullHeight - side)
        return intArrayOf(left, regionTop, side, side)
    }

    /** [sharpness] over one block of a copy. */
    private fun blockSharpness(luma: Luma, left: Int, top: Int, side: Int): Double {
        var sum = 0L
        val right = min(luma.width - 1, left + side)
        val bottom = min(luma.height - 1, top + side)
        for (y in max(0, top) until bottom) {
            for (x in max(0, left) until right) {
                val here = luma.at(x, y)
                val across = luma.at(x + 1, y) - here
                val down = luma.at(x, y + 1) - here
                sum += across * across + down * down
            }
        }
        return sum.toDouble()
    }

    /**
     * How much a frame's pixel counts towards the average, by how far its 3x3 sum of brightness
     * is from the reference's, nine times [weight]'s difference in means. Looked up, since it is
     * asked of every pixel of every frame.
     */
    private val WEIGHT_BY_SUM_DIFFERENCE = IntArray(9 * 255 + 1) {
        weight(0, (it / 9f).roundToInt())
    }

    /**
     * The sum of the brightness over the 3x3 square around each pixel of a strip, which is what
     * frames are compared on: nine times the local mean, in which the sensor's grain averages out
     * while a moved edge does not. The strip's edge pixels repeat outwards.
     */
    fun localSums(argb: IntArray, width: Int, height: Int): IntArray {
        val count = width * height
        val luma = IntArray(count) { luma(argb[it]) }
        val across = IntArray(count)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                across[row + x] = luma[row + max(0, x - 1)] + luma[row + x] +
                    luma[row + min(width - 1, x + 1)]
            }
        }
        val sums = IntArray(count)
        for (y in 0 until height) {
            val above = max(0, y - 1) * width
            val row = y * width
            val below = min(height - 1, y + 1) * width
            for (x in 0 until width) {
                sums[row + x] = across[above + x] + across[row + x] + across[below + x]
            }
        }
        return sums
    }

    /**
     * How much a frame's pixel counts towards the average, from how far its local mean is from
     * the reference's: in full up to [AGREE], not at all from [DISAGREE], and in between, less
     * the further it is.
     */
    fun weight(referenceMean: Int, frameMean: Int): Int {
        val difference = abs(referenceMean - frameMean)
        if (difference <= AGREE) return FULL_WEIGHT
        if (difference >= DISAGREE) return 0
        return FULL_WEIGHT * (DISAGREE - difference) / (DISAGREE - AGREE)
    }

    /** Running sums for one strip of the average, which starts as the reference alone. */
    class Accumulator(
        /** The reference's own pixels, whose alpha the average keeps. */
        private val reference: IntArray,
        /** The strip's width in pixels. */
        val width: Int,
        /** The strip's height in pixels. */
        val height: Int,
    ) {
        /** The reference's 3x3 sums of brightness, which every frame is compared with. */
        private val referenceSums = localSums(reference, width, height)

        /** The weighted sums of red. */
        private val red = IntArray(width * height) { FULL_WEIGHT * ((reference[it] shr 16) and 0xFF) }

        /** The weighted sums of green. */
        private val green = IntArray(width * height) { FULL_WEIGHT * ((reference[it] shr 8) and 0xFF) }

        /** The weighted sums of blue. */
        private val blue = IntArray(width * height) { FULL_WEIGHT * (reference[it] and 0xFF) }

        /** The sums of the weights. */
        private val weights = IntArray(width * height) { FULL_WEIGHT }

        /**
         * Adds a frame already lined up with the reference.
         *
         * @param frame its pixels, which this may change where they are not valid
         * @param valid which of its pixels hold a value, or null for all: a frame that moved has
         *  nothing to give along the edge it moved away from. Those take the reference's pixels,
         *  so the squares compared beside them are whole, and are left out.
         */
        fun add(frame: IntArray, valid: BooleanArray?) {
            if (valid != null) {
                for (i in frame.indices) if (!valid[i]) frame[i] = reference[i]
            }
            val sums = localSums(frame, width, height)
            for (i in weights.indices) {
                if (valid != null && !valid[i]) continue
                val weight = WEIGHT_BY_SUM_DIFFERENCE[abs(referenceSums[i] - sums[i])]
                if (weight == 0) continue
                val pixel = frame[i]
                red[i] += weight * ((pixel shr 16) and 0xFF)
                green[i] += weight * ((pixel shr 8) and 0xFF)
                blue[i] += weight * (pixel and 0xFF)
                weights[i] += weight
            }
        }

        /** The average so far, as packed ARGB pixels. */
        fun average(): IntArray = IntArray(weights.size) { i ->
            val weight = weights[i]
            val half = weight / 2
            val r = (red[i] + half) / weight
            val g = (green[i] + half) / weight
            val b = (blue[i] + half) / weight
            (reference[i] and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
        }
    }
}
