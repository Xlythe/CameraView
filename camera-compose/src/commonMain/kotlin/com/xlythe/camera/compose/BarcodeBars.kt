package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Measures a 1D code's corners from its bars, so every platform's scanner gives the same box
 * round the same code: some give the line they read across it, some a box round the part they
 * read, some a box round all of it. The line through the middle of what the scanner gave, along
 * the code, is run out to the code's outermost bars, and moved each way across the code for as
 * long as the pixels beside it show the same bars.
 */
internal object BarcodeBars {
    /** How alike a line beside the middle one must be for the bars to go on through it. */
    private const val SAME_BARS = 0.85f

    /** The light run, in narrowest bars, that ends a 1D code: its quiet zone's least. */
    private const val QUIET_MODULES = 5

    /** A 1D code's symbologies. */
    private val ONE_D = setOf(
        BarcodeFormat.CODABAR, BarcodeFormat.CODE_39, BarcodeFormat.CODE_93,
        BarcodeFormat.CODE_128, BarcodeFormat.EAN_8, BarcodeFormat.EAN_13, BarcodeFormat.ITF,
        BarcodeFormat.UPC_A, BarcodeFormat.UPC_E)

    /**
     * [found] with its corners measured from its bars in [luma], where it's a 1D code whose bars
     * hold all of what the scanner gave; otherwise as it was.
     */
    fun measured(found: FoundBarcode, luma: UprightLuma): FoundBarcode {
        if (found.format !in ONE_D || found.corners.size < 2) return found
        val points = found.corners.map { Offset(it.x * luma.width, it.y * luma.height) }
        val corners = measure(Pixels(luma), points) ?: return found
        return FoundBarcode(
            found.format, found.value,
            corners.map { Offset(it.x / luma.width, it.y / luma.height) })
    }

    /** The corners of the code that [points] are on, in pixels, or null where it can't tell. */
    private fun measure(pixels: Pixels, points: List<Offset>): List<Offset>? {
        val middle = Offset(points.sumOf { it.x.toDouble() }.toFloat() / points.size,
            points.sumOf { it.y.toDouble() }.toFloat() / points.size)
        val reach = points.maxOf { (it - middle).getDistance() } + 1f
        val along = alongTheCode(pixels, points, middle, reach) ?: return null
        val across = Offset(-along.y, along.x)
        // How far along the code the scanner's points go each way.
        val span = (points.maxOf { abs((it - middle).dot(along)) } + 1f).toInt()
        // Dark or light against the middle of the shades where the scanner found the code.
        val inner = (-span..span).mapNotNull { pixels[middle + along * it.toFloat()] }
        if (inner.isEmpty()) return null
        val threshold = (inner.min() + inner.max()) / 2
        fun dark(t: Int, s: Int = 0): Boolean? =
            pixels[middle + along * t.toFloat() + across * s.toFloat()]?.let { it < threshold }
        val inside = (-span..span).filter { dark(it) == true }
        if (inside.isEmpty()) return null
        val module = narrowestRun(inside)
        val quiet = QUIET_MODULES * module
        fun outermost(start: Int, step: Int): Int {
            var last = start
            var gap = 0
            var t = start + step
            while (gap < quiet) {
                when (dark(t)) {
                    null -> break
                    true -> {
                        last = t
                        gap = 0
                    }
                    false -> gap++
                }
                t += step
            }
            return last
        }
        val from = outermost(inside.first(), -1)
        val to = outermost(inside.last(), 1)
        val bars = BooleanArray(to - from + 1) { dark(from + it) == true }
        // How far a stretch of the bars goes one way across the code, and how far along it it
        // has moved there: a code at a slant to the line read across it moves a little with each
        // line, and a line sampled between pixels moves a pixel at a time.
        fun extent(stretch: IntRange, step: Int): Pair<Int, Int> {
            var last = 0
            var lastShift = 0
            var s = step
            val size = stretch.last - stretch.first + 1
            // How many of the stretch's pixels match its bars on line s, moved shift along.
            fun matches(shift: Int): Int? {
                var matches = 0
                for (i in stretch) {
                    val shade = dark(from + i + shift, s) ?: return null
                    if (shade == bars[i]) matches++
                }
                return matches
            }
            while (true) {
                var best = matches(lastShift) ?: return last to lastShift
                var bestShift = lastShift
                // The bars move only where the line no longer matches all but a few of them.
                if (best < UNMOVED_BARS * size) {
                    for (shift in lastShift - MAX_SHIFT..lastShift + MAX_SHIFT) {
                        if (shift == lastShift) continue
                        val moved = matches(shift) ?: continue
                        if (moved > best) {
                            best = moved
                            bestShift = shift
                        }
                    }
                }
                if (best < SAME_BARS * size) return last to lastShift
                last = s
                lastShift = bestShift
                s += step
            }
        }
        // The code's top and bottom edges, each through where its first and last thirds end: the
        // line read across it may run at a slant to them.
        val third = max(1, bars.size / 3)
        val head = 0 until third
        val tail = bars.size - third until bars.size
        val (headTop, headTopShift) = extent(head, -1)
        val (tailTop, tailTopShift) = extent(tail, -1)
        val (headBottom, headBottomShift) = extent(head, 1)
        val (tailBottom, tailBottomShift) = extent(tail, 1)
        if (min(headBottom - headTop, tailBottom - tailTop) < MIN_BAR_HEIGHT) return null
        // Each pixel's edge is half a pixel out from the middle sampled.
        val first = from - 0.5f
        val last = to + 0.5f
        // Where each third's middle is along the code, which its edges are measured at.
        val headAt = from + (third - 1) / 2f
        val tailAt = to - (third - 1) / 2f
        fun edge(headEdge: Int, tailEdge: Int, t: Float): Float =
            headEdge + (tailEdge - headEdge) * (t - headAt) / (tailAt - headAt)
        // The bars must run as far along the code as the scanner read it, so a blurred end never
        // shortens it. Across the code, the bars are surer than a scanner's corners, which some
        // place well off a 1D code's ends.
        val slack = max(4f, (last - first) * 0.05f)
        val holdsAll = points.all {
            val t = (it - middle).dot(along)
            t >= first - slack && t <= last + slack
        }
        if (!holdsAll) return null
        fun at(t: Float, s: Float) = middle + along * t + across * s
        return listOf(
            at(first + headTopShift, edge(headTop, tailTop, first) - 0.5f),
            at(last + tailTopShift, edge(headTop, tailTop, last) - 0.5f),
            at(last + tailBottomShift, edge(headBottom, tailBottom, last) + 0.5f),
            at(first + headBottomShift, edge(headBottom, tailBottom, first) + 0.5f))
    }

    /**
     * The unit direction along the code, across its bars: of the directions between any two of
     * [points], the one whose line through [middle] crosses the most bars more than the line
     * across it does, which runs down a bar.
     */
    private fun alongTheCode(
        pixels: Pixels,
        points: List<Offset>,
        middle: Offset,
        reach: Float,
    ): Offset? {
        var best: Offset? = null
        var bestScore = 0
        for (i in points.indices) {
            for (j in i + 1 until points.size) {
                val d = points[j] - points[i]
                val length = d.getDistance()
                if (length < 2f) continue
                val u = d / length
                val score = crossings(pixels, middle, u, reach) -
                    crossings(pixels, middle, Offset(-u.y, u.x), reach)
                if (score > bestScore) {
                    bestScore = score
                    best = u
                }
            }
        }
        return best
    }

    /** How many times the line through [middle] along [u] turns from dark to light or back. */
    private fun crossings(pixels: Pixels, middle: Offset, u: Offset, reach: Float): Int {
        val shades = (-reach.toInt()..reach.toInt()).mapNotNull { pixels[middle + u * it.toFloat()] }
        if (shades.isEmpty()) return 0
        val threshold = (shades.min() + shades.max()) / 2
        if (shades.max() - shades.min() < MIN_CONTRAST) return 0
        var count = 0
        for (k in 1 until shades.size) {
            if ((shades[k] < threshold) != (shades[k - 1] < threshold)) count++
        }
        return count
    }

    /** The share of a line's pixels that match the bars, at which they haven't moved along it. */
    private const val UNMOVED_BARS = 0.97f

    /** The most pixels the bars may move along the code from one line across it to the next. */
    private const val MAX_SHIFT = 2

    /** The fewest pixels a code's bars are measured to run across it, below which it's a guess. */
    private const val MIN_BAR_HEIGHT = 4

    /** The least difference in shade between a bar and a space. */
    private const val MIN_CONTRAST = 24

    /** The shortest run of consecutive values in [sorted], a sorted list of distinct ints. */
    private fun narrowestRun(sorted: List<Int>): Int {
        var narrowest = Int.MAX_VALUE
        var run = 1
        for (k in 1 until sorted.size) {
            if (sorted[k] == sorted[k - 1] + 1) {
                run++
            } else {
                narrowest = min(narrowest, run)
                run = 1
            }
        }
        return min(narrowest, run)
    }

    /** The dot product of two vectors. */
    private fun Offset.dot(other: Offset): Float = x * other.x + y * other.y

    /** A luma's shades by point, the pixel a point lies in; null outside it. */
    private class Pixels(
        /** The luma. */
        private val luma: UprightLuma,
    ) {
        operator fun get(point: Offset): Int? {
            val x = floor(point.x).toInt()
            val y = floor(point.y).toInt()
            if (x < 0 || y < 0 || x >= luma.width || y >= luma.height) return null
            return luma.bytes[y * luma.width + x].toInt() and 0xFF
        }
    }
}
