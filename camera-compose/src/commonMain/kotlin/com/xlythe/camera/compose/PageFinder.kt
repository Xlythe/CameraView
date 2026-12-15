package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * camera-view's document finder, which its framing analysis and picture crop find pages with,
 * in common code for the platforms with no detector of their own: the desktop's.
 *
 * The brightness is averaged down to no more than [SIZE] pixels across. A page is the largest
 * patch, lighter or darker than its surroundings by Otsu's threshold, that the middle of the
 * frame falls in and that doesn't fill it; its corners are the four points of its outline that
 * enclose the most area. It keeps its arrays from frame to frame.
 */
internal class PageFinder : DocumentEngine {
    /** The shrunk frame's brightness. */
    private var shrunk = IntArray(0)

    override fun find(luma: UprightLuma): FoundDocument? {
        val width = luma.width
        val height = luma.height
        val factor = (max(width, height) + SIZE - 1) / SIZE
        val shrunkWidth = width / max(1, factor)
        val shrunkHeight = height / max(1, factor)
        if (min(shrunkWidth, shrunkHeight) < MIN_SHRUNK_SIDE) return null
        shrink(luma, factor, shrunkWidth, shrunkHeight)
        val page = findPage(shrunk, shrunkWidth, shrunkHeight) ?: return null
        // The blocks cover the frame but for the few pixels past the last whole one.
        val coveredX = shrunkWidth * factor / width.toFloat()
        val coveredY = shrunkHeight * factor / height.toFloat()
        return FoundDocument(
            page.corners.map { Offset(it.x * coveredX, it.y * coveredY) },
            confidence(page.fill, page.contrast))
    }

    override fun close() {}

    /** Averages [luma] over square blocks of [factor] pixels a side into [shrunk]. */
    private fun shrink(luma: UprightLuma, factor: Int, shrunkWidth: Int, shrunkHeight: Int) {
        val size = shrunkWidth * shrunkHeight
        if (shrunk.size != size) shrunk = IntArray(size)
        val bytes = luma.bytes
        val stride = luma.width
        val area = factor * factor
        val sums = IntArray(shrunkWidth)
        for (y in 0 until shrunkHeight) {
            sums.fill(0)
            for (k in 0 until factor) {
                var at = (y * factor + k) * stride
                for (x in 0 until shrunkWidth) {
                    var sum = 0
                    for (j in 0 until factor) sum += bytes[at++].toInt() and 0xFF
                    sums[x] += sum
                }
            }
            val row = y * shrunkWidth
            for (x in 0 until shrunkWidth) shrunk[row + x] = sums[x] / area
        }
    }

    /** A page found in the shrunk frame, and how cleanly it stands out. */
    class Page(
        /** Its corners as fractions of the shrunk frame, clockwise from the top left. */
        val corners: List<Offset>,
        /** How much of what its corners enclose it fills, from 0.85 to 1. */
        val fill: Float,
        /** How far apart its shade and its surroundings' are, from 0 to 1. */
        val contrast: Float,
    )

    companion object {
        /** The longest side the frame is shrunk to. */
        const val SIZE = 256

        /** The fewest pixels the shrunk frame has across its shorter side for a page to be read. */
        private const val MIN_SHRUNK_SIDE = 16

        /** The contrast at which a page counts as fully standing out from what it lies on. */
        private const val FULL_CONTRAST = 0.4f

        /** The least share of the frame a page takes. */
        private const val MIN_PAGE_SHARE = 0.08f

        /** The most share of the frame a page takes; more, and there's nothing to square up. */
        private const val MAX_PAGE_SHARE = 0.97f

        /** How much of what the four corners enclose the patch must fill, to be four-sided. */
        private const val MIN_FILL = 0.85f

        /**
         * The most of a patch's pixels that may lie on the frame's edge, as a share of the edge:
         * more, and it runs out of the frame, so it's the background, or a page cut off.
         */
        private const val MAX_EDGE_SHARE = 0.01f

        /**
         * How sure the finder is, from 0 to 1: half from how fully the page fills its four
         * corners, and half from how far its shade is from what it lies on.
         */
        fun confidence(fill: Float, contrast: Float): Float {
            val squareness = ((fill - MIN_FILL) / (1 - MIN_FILL)).coerceIn(0f, 1f)
            val standsOut = (contrast / FULL_CONTRAST).coerceIn(0f, 1f)
            return (squareness + standsOut) / 2
        }

        /**
         * The page in a brightness image of [width] by [height], each pixel 0 to 255, row by
         * row, or null where there's none to find.
         */
        fun findPage(luma: IntArray, width: Int, height: Int): Page? {
            val pixels = width * height
            val threshold = otsu(luma, pixels)
            var best: List<Offset>? = null
            var bestArea = 0
            var bestFill = 0f
            var bestBright = false
            for (bright in listOf(false, true)) {
                val mask = BooleanArray(pixels) { (luma[it] > threshold) == bright }
                val patch = patchAtMiddle(mask, width, height) ?: continue
                // Text leaves holes in a page's patch; the area within its outline is what counts.
                val area = spanArea(patch, width)
                if (area < MIN_PAGE_SHARE * pixels || area > MAX_PAGE_SHARE * pixels ||
                    area <= bestArea ||
                    onEdge(patch, width, height) > MAX_EDGE_SHARE * 2 * (width + height)) {
                    continue
                }
                val quad = corners(patch, width) ?: continue
                if (area < MIN_FILL * areaOf(quad)) continue
                best = quad
                bestArea = area
                bestFill = min(1.0, area / areaOf(quad)).toFloat()
                bestBright = bright
            }
            val quad = best ?: return null
            val fractions = quad.map {
                Offset(
                    ((it.x + 0.5f) / width).coerceIn(0f, 1f),
                    ((it.y + 0.5f) / height).coerceIn(0f, 1f))
            }
            if (!isConvexClockwise(fractions)) return null
            return Page(fractions, bestFill, contrast(luma, pixels, threshold, bestBright))
        }

        /** Otsu's threshold: the brightness that best splits the image into two shades. */
        fun otsu(luma: IntArray, count: Int): Int {
            val histogram = IntArray(256)
            for (i in 0 until count) histogram[luma[i]]++
            val total = count.toDouble()
            var sum = 0.0
            for (i in 0 until 256) sum += i * histogram[i].toDouble()
            var below = 0.0
            var weight = 0.0
            var bestSpread = -1.0
            var best = 127
            for (t in 0 until 256) {
                weight += histogram[t]
                if (weight == 0.0) continue
                val rest = total - weight
                if (rest == 0.0) break
                below += t * histogram[t].toDouble()
                val meanBelow = below / weight
                val meanAbove = (sum - below) / rest
                val spread = weight * rest * (meanBelow - meanAbove) * (meanBelow - meanAbove)
                if (spread > bestSpread) {
                    bestSpread = spread
                    best = t
                }
            }
            return best
        }

        /**
         * How far apart the page's shade and its surroundings' are, from 0 to 1: the mean
         * brightness on the page's side of the threshold against the mean on the other.
         */
        private fun contrast(luma: IntArray, count: Int, threshold: Int, brightPage: Boolean): Float {
            var pageSum = 0L
            var restSum = 0L
            var pageCount = 0
            var restCount = 0
            for (i in 0 until count) {
                val value = luma[i]
                if ((value > threshold) == brightPage) {
                    pageSum += value
                    pageCount++
                } else {
                    restSum += value
                    restCount++
                }
            }
            if (pageCount == 0 || restCount == 0) return 0f
            return abs(pageSum / pageCount.toFloat() - restSum / restCount.toFloat()) / 255f
        }

        /**
         * The pixels of the mask's patch that the image's middle, or the nearest masked pixel to
         * it within a fifth of the image, falls in, as indices; or null.
         */
        private fun patchAtMiddle(mask: BooleanArray, width: Int, height: Int): IntArray? {
            var seed = -1
            val reach = max(width, height) / 5
            var nearest = Double.MAX_VALUE
            val cx = width / 2
            val cy = height / 2
            for (y in max(0, cy - reach)..min(height - 1, cy + reach)) {
                for (x in max(0, cx - reach)..min(width - 1, cx + reach)) {
                    if (mask[y * width + x]) {
                        val d = hypot((x - cx).toDouble(), (y - cy).toDouble())
                        if (d < nearest) {
                            nearest = d
                            seed = y * width + x
                        }
                    }
                }
            }
            if (seed < 0) return null
            val seen = BooleanArray(mask.size)
            val found = IntArray(mask.size)
            var count = 0
            // The patch's pixels double as the queue: each is visited once, in the order found.
            found[count++] = seed
            seen[seed] = true
            var next = 0
            while (next < count) {
                val at = found[next++]
                val x = at % width
                val y = at / width
                if (x > 0 && !seen[at - 1] && mask[at - 1]) {
                    seen[at - 1] = true; found[count++] = at - 1
                }
                if (x < width - 1 && !seen[at + 1] && mask[at + 1]) {
                    seen[at + 1] = true; found[count++] = at + 1
                }
                if (y > 0 && !seen[at - width] && mask[at - width]) {
                    seen[at - width] = true; found[count++] = at - width
                }
                if (y < height - 1 && !seen[at + width] && mask[at + width]) {
                    seen[at + width] = true; found[count++] = at + width
                }
            }
            return found.copyOf(count)
        }

        /** The area within a patch's outline, row by row, so holes in it count. */
        private fun spanArea(patch: IntArray, width: Int): Int {
            val spans = HashMap<Int, IntArray>()
            for (at in patch) {
                val y = at / width
                val x = at % width
                val span = spans[y]
                if (span == null) {
                    spans[y] = intArrayOf(x, x)
                } else {
                    span[0] = min(span[0], x)
                    span[1] = max(span[1], x)
                }
            }
            return spans.values.sumOf { it[1] - it[0] + 1 }
        }

        /** How many of a patch's pixels lie on the image's edge. */
        private fun onEdge(patch: IntArray, width: Int, height: Int): Int = patch.count {
            val x = it % width
            val y = it / width
            x == 0 || y == 0 || x == width - 1 || y == height - 1
        }

        /**
         * The four points of a patch's outline that enclose the most area, clockwise from the
         * top left, in pixels; or null for a patch too small to have four.
         */
        private fun corners(patch: IntArray, width: Int): List<Offset>? {
            // Each row's ends are enough to find the outline's convex hull.
            var minY = Int.MAX_VALUE
            var maxY = Int.MIN_VALUE
            for (at in patch) {
                minY = min(minY, at / width)
                maxY = max(maxY, at / width)
            }
            val rows = maxY - minY + 1
            val left = IntArray(rows) { Int.MAX_VALUE }
            val right = IntArray(rows) { Int.MIN_VALUE }
            for (at in patch) {
                val y = at / width - minY
                val x = at % width
                left[y] = min(left[y], x)
                right[y] = max(right[y], x)
            }
            val points = ArrayList<Offset>()
            for (y in 0 until rows) {
                if (left[y] <= right[y]) {
                    val top = (y + minY).toFloat()
                    points.add(Offset(left[y].toFloat(), top))
                    points.add(Offset(right[y] + 1f, top))
                    points.add(Offset(left[y].toFloat(), top + 1))
                    points.add(Offset(right[y] + 1f, top + 1))
                }
            }
            val hull = hull(points)
            if (hull.size < 4) return null
            // The largest quadrilateral on the hull: for each diagonal, the farthest point on
            // either side of it.
            val n = hull.size
            var bestArea = -1.0
            var best: IntArray? = null
            for (i in 0 until n) {
                for (j in i + 2 until n) {
                    var farA = -1
                    var farB = -1
                    var areaA = 0.0
                    var areaB = 0.0
                    for (k in 0 until n) {
                        if (k == i || k == j) continue
                        val area = abs(turn(hull[i], hull[j], hull[k]) / 2)
                        if (k in (i + 1) until j) {
                            if (area > areaA) {
                                areaA = area
                                farA = k
                            }
                        } else if (area > areaB) {
                            areaB = area
                            farB = k
                        }
                    }
                    if (farA >= 0 && farB >= 0 && areaA + areaB > bestArea) {
                        bestArea = areaA + areaB
                        best = intArrayOf(i, farA, j, farB)
                    }
                }
            }
            val chosen = best ?: return null
            return clockwiseFromTopLeftCorner(chosen.map { hull[it] })
        }

        /** The convex hull of points, by Andrew's monotone chain, its points in order round it. */
        private fun hull(points: MutableList<Offset>): List<Offset> {
            points.sortWith(compareBy<Offset> { it.x }.thenBy { it.y })
            val hull = ArrayList<Offset>()
            for (pass in 0 until 2) {
                val start = hull.size
                for (i in points.indices) {
                    val p = points[if (pass == 0) i else points.size - 1 - i]
                    while (hull.size >= start + 2 &&
                        turn(hull[hull.size - 2], hull[hull.size - 1], p) <= 0) {
                        hull.removeAt(hull.size - 1)
                    }
                    hull.add(p)
                }
                hull.removeAt(hull.size - 1)
            }
            return hull
        }

        private fun turn(o: Offset, a: Offset, b: Offset): Double =
            (a.x - o.x) * (b.y - o.y).toDouble() - (a.y - o.y) * (b.x - o.x).toDouble()

        /**
         * Four points clockwise as the screen draws, from the one whose coordinates sum least,
         * as camera-view orders them.
         */
        private fun clockwiseFromTopLeftCorner(quad: List<Offset>): List<Offset> {
            val mx = quad.sumOf { it.x.toDouble() } / 4
            val my = quad.sumOf { it.y.toDouble() } / 4
            val sorted = quad.sortedBy { atan2(it.y - my, it.x - mx) }
            var first = 0
            for (i in 1 until 4) {
                if (sorted[i].x + sorted[i].y < sorted[first].x + sorted[first].y) first = i
            }
            return List(4) { sorted[(first + it) % 4] }
        }

        /** The area a quadrilateral encloses. */
        private fun areaOf(quad: List<Offset>): Double {
            var area = 0.0
            for (i in 0 until 4) {
                val j = (i + 1) % 4
                area += quad[i].x.toDouble() * quad[j].y - quad[j].x.toDouble() * quad[i].y
            }
            return abs(area) / 2
        }

        /**
         * Whether four corners, as fractions of the image, make a shape a page can be: each
         * within the image, every turn clockwise as the screen draws, and an area to speak of.
         */
        private fun isConvexClockwise(corners: List<Offset>): Boolean {
            if (corners.any { it.x !in 0f..1f || it.y !in 0f..1f }) return false
            var area = 0.0
            for (i in 0 until 4) {
                val a = corners[i]
                val b = corners[(i + 1) % 4]
                val c = corners[(i + 2) % 4]
                val cross = (b.x - a.x).toDouble() * (c.y - b.y) - (b.y - a.y).toDouble() * (c.x - b.x)
                if (cross <= 0) return false
                area += a.x.toDouble() * b.y - b.x.toDouble() * a.y
            }
            return area / 2 > 1e-4
        }
    }
}
