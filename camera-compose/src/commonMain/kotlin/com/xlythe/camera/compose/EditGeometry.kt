package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Matrix
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where each pixel of a stored picture lands once its orientation and [PictureEdits] are applied,
 * as camera-view's editor places it on Android, so a preview drawn here and a picture exported
 * there agree: the perspective, then the quarter turn, then the flips, then the straightening
 * about the middle, then the crop.
 */
internal class EditGeometry(
    /** The stored picture's width, in pixels. */
    storedWidth: Int,
    /** The stored picture's height, in pixels. */
    storedHeight: Int,
    /** How the stored picture turns upright. */
    orientation: MediaOrientation,
    /** The changes made to the upright picture. */
    edits: PictureEdits,
) {
    /** The upright picture's width. */
    val uprightWidth: Int

    /** The upright picture's height. */
    val uprightHeight: Int

    /** The turned, flipped and straightened picture's width, before the crop. */
    val frameWidth: Float

    /** The turned, flipped and straightened picture's height, before the crop. */
    val frameHeight: Float

    /** The edited picture's width, at the stored picture's resolution. */
    val outputWidth: Int

    /** The edited picture's height, at the stored picture's resolution. */
    val outputHeight: Int

    /** Maps stored pixels to upright ones. */
    val storedToUpright: Matrix3 = orientationMatrix(storedWidth, storedHeight, orientation)

    /** Maps upright pixels to edited ones. */
    val uprightToOutput: Matrix3

    init {
        val transposed = orientation.rotationDegrees % 180 != 0
        uprightWidth = if (transposed) storedHeight else storedWidth
        uprightHeight = if (transposed) storedWidth else storedHeight

        // The perspective, which squares up a rectangle the picture shows at an angle.
        val corners = edits.perspective
        var toOutput: Matrix3
        val squaredWidth: Int
        val squaredHeight: Int
        if (corners == null) {
            toOutput = Matrix3.IDENTITY
            squaredWidth = uprightWidth
            squaredHeight = uprightHeight
        } else {
            val pixels = corners.toPixels(uprightWidth.toFloat(), uprightHeight.toFloat())
            val size = Perspective.outputSize(pixels, uprightWidth.toFloat(), uprightHeight.toFloat())
            squaredWidth = size.first
            squaredHeight = size.second
            toOutput = Matrix3.polyToPoly(
                pixels,
                floatArrayOf(0f, 0f, squaredWidth.toFloat(), 0f, squaredWidth.toFloat(),
                    squaredHeight.toFloat(), 0f, squaredHeight.toFloat()),
            )
        }

        // The quarter turn and the flips, which move the picture whole.
        val turn = edits.rotationDegrees
        toOutput = toOutput.then(turnMatrix(squaredWidth.toDouble(), squaredHeight.toDouble(), turn))
        val turned = turn % 180 != 0
        val width = (if (turned) squaredHeight else squaredWidth).toFloat()
        val height = (if (turned) squaredWidth else squaredHeight).toFloat()
        frameWidth = width
        frameHeight = height
        if (edits.flippedHorizontally) {
            toOutput = toOutput.then(Matrix3.scale(-1.0, 1.0)).then(Matrix3.translate(width.toDouble(), 0.0))
        }
        if (edits.flippedVertically) {
            toOutput = toOutput.then(Matrix3.scale(1.0, -1.0)).then(Matrix3.translate(0.0, height.toDouble()))
        }

        // The straightening, about the middle, inside the same frame.
        if (edits.straightenDegrees != 0f) {
            toOutput = toOutput.then(Matrix3.rotate(edits.straightenDegrees.toDouble(), width / 2.0, height / 2.0))
        }

        // The crop, rounded as the edge pixels are.
        val crop = edits.crop
        if (crop == null) {
            outputWidth = width.roundHalfUp()
            outputHeight = height.roundHalfUp()
        } else {
            val left = crop.left * width
            val top = crop.top * height
            toOutput = toOutput.then(Matrix3.translate(-left.toDouble(), -top.toDouble()))
            outputWidth = max(1, (crop.right * width).roundHalfUp() - left.roundHalfUp())
            outputHeight = max(1, (crop.bottom * height).roundHalfUp() - top.roundHalfUp())
        }
        uprightToOutput = toOutput
    }

    /** Maps stored pixels to edited ones. */
    val storedToOutput: Matrix3 get() = storedToUpright.then(uprightToOutput)

    companion object {
        /**
         * The orientation a picture stored as [orientation] has once [edits]' quarter turn and
         * flips are made by its orientation alone.
         */
        fun combine(orientation: MediaOrientation, edits: PictureEdits): MediaOrientation {
            var linear = linear(orientation.rotationDegrees, orientation.isMirrored)
            linear = multiply(linear(edits.rotationDegrees, false), linear)
            if (edits.flippedHorizontally) linear = multiply(intArrayOf(-1, 0, 0, 1), linear)
            if (edits.flippedVertically) linear = multiply(intArrayOf(1, 0, 0, -1), linear)
            return MediaOrientation.entries.first { linear(it.rotationDegrees, it.isMirrored).contentEquals(linear) }
        }

        /**
         * The 2x2 matrix {a, b, c, d}, mapping (x, y) to (ax + by, cx + dy), of an orientation:
         * its turn, then its mirroring, as [MediaOrientation] says.
         */
        private fun linear(rotation: Int, mirrored: Boolean): IntArray {
            var matrix = intArrayOf(1, 0, 0, 1)
            // A clockwise quarter turn on a screen, where y points down.
            repeat(rotation / 90) { matrix = multiply(intArrayOf(0, -1, 1, 0), matrix) }
            return if (mirrored) multiply(intArrayOf(-1, 0, 0, 1), matrix) else matrix
        }

        /** [a] times [b], 2x2 matrices. */
        private fun multiply(a: IntArray, b: IntArray) = intArrayOf(
            a[0] * b[0] + a[1] * b[2], a[0] * b[1] + a[1] * b[3],
            a[2] * b[0] + a[3] * b[2], a[2] * b[1] + a[3] * b[3],
        )

        /** Maps a stored picture's pixels to the upright picture's, as [orientation] says. */
        fun orientationMatrix(width: Int, height: Int, orientation: MediaOrientation): Matrix3 {
            val turned = turnMatrix(width.toDouble(), height.toDouble(), orientation.rotationDegrees)
            if (!orientation.isMirrored) return turned
            val uprightWidth = if (orientation.rotationDegrees % 180 != 0) height else width
            return turned.then(Matrix3.scale(-1.0, 1.0)).then(Matrix3.translate(uprightWidth.toDouble(), 0.0))
        }

        /** Turns a picture of a size clockwise by [degrees], a multiple of 90, keeping it in view. */
        private fun turnMatrix(width: Double, height: Double, degrees: Int): Matrix3 = when (degrees) {
            90 -> Matrix3.rotate(90.0, 0.0, 0.0).then(Matrix3.translate(height, 0.0))
            180 -> Matrix3.rotate(180.0, 0.0, 0.0).then(Matrix3.translate(width, height))
            270 -> Matrix3.rotate(270.0, 0.0, 0.0).then(Matrix3.translate(0.0, width))
            else -> Matrix3.IDENTITY
        }

        /** Rounds half up, as Java's Math.round does. */
        private fun Float.roundHalfUp(): Int = floor(this + 0.5f).toInt()
    }
}

/**
 * A 3x3 matrix with perspective, row-major, in doubles: x' = (a x + b y + c) / (g x + h y + i).
 * [then] composes as Android's postConcat does: this one first, then the other.
 */
internal class Matrix3(
    /** The nine values, row by row. */
    private val values: DoubleArray,
) {
    /** This, then [other]. */
    fun then(other: Matrix3): Matrix3 {
        val a = other.values
        val b = values
        val out = DoubleArray(9)
        for (row in 0 until 3) {
            for (column in 0 until 3) {
                out[row * 3 + column] = a[row * 3] * b[column] + a[row * 3 + 1] * b[3 + column] +
                    a[row * 3 + 2] * b[6 + column]
            }
        }
        return Matrix3(out)
    }

    /** Where the point ([x], [y]) lands. */
    fun map(x: Double, y: Double): Pair<Double, Double> {
        val w = values[6] * x + values[7] * y + values[8]
        return (values[0] * x + values[1] * y + values[2]) / w to (values[3] * x + values[4] * y + values[5]) / w
    }

    /** Where [point] lands. */
    fun map(point: Offset): Offset = map(point.x.toDouble(), point.y.toDouble()).let { Offset(it.first.toFloat(), it.second.toFloat()) }

    /** The matrix that undoes this one, or null where it can't be undone. */
    fun inverse(): Matrix3? {
        val m = values
        val c00 = m[4] * m[8] - m[5] * m[7]
        val c01 = m[5] * m[6] - m[3] * m[8]
        val c02 = m[3] * m[7] - m[4] * m[6]
        val determinant = m[0] * c00 + m[1] * c01 + m[2] * c02
        if (abs(determinant) < 1e-12) return null
        val inverse = doubleArrayOf(
            c00, m[2] * m[7] - m[1] * m[8], m[1] * m[5] - m[2] * m[4],
            c01, m[0] * m[8] - m[2] * m[6], m[2] * m[3] - m[0] * m[5],
            c02, m[1] * m[6] - m[0] * m[7], m[0] * m[4] - m[1] * m[3],
        )
        return Matrix3(DoubleArray(9) { inverse[it] / determinant })
    }

    /** This as Compose's 4x4 matrix, perspective and all, for a canvas to draw with. */
    fun toCompose(): Matrix {
        val m = Matrix()
        m.values.fill(0f)
        m.values[Matrix.ScaleX] = values[0].toFloat()
        m.values[Matrix.SkewX] = values[1].toFloat()
        m.values[Matrix.TranslateX] = values[2].toFloat()
        m.values[Matrix.SkewY] = values[3].toFloat()
        m.values[Matrix.ScaleY] = values[4].toFloat()
        m.values[Matrix.TranslateY] = values[5].toFloat()
        m.values[Matrix.Perspective0] = values[6].toFloat()
        m.values[Matrix.Perspective1] = values[7].toFloat()
        m.values[Matrix.Perspective2] = values[8].toFloat()
        m.values[Matrix.ScaleZ] = 1f
        return m
    }

    companion object {
        /** Leaves every point where it is. */
        val IDENTITY = Matrix3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))

        /** Moves every point by ([dx], [dy]). */
        fun translate(dx: Double, dy: Double) = Matrix3(doubleArrayOf(1.0, 0.0, dx, 0.0, 1.0, dy, 0.0, 0.0, 1.0))

        /** Scales about the origin. */
        fun scale(sx: Double, sy: Double) = Matrix3(doubleArrayOf(sx, 0.0, 0.0, 0.0, sy, 0.0, 0.0, 0.0, 1.0))

        /** Turns clockwise, on a screen whose y runs down, by [degrees] about ([px], [py]). */
        fun rotate(degrees: Double, px: Double, py: Double): Matrix3 {
            // Exact for quarter turns, as Android's matrix is, so a turned picture keeps its pixels.
            val quarters = degrees / 90
            val (sin, cos) = if (quarters == floor(quarters)) {
                when (((quarters.toInt() % 4) + 4) % 4) {
                    0 -> 0.0 to 1.0
                    1 -> 1.0 to 0.0
                    2 -> 0.0 to -1.0
                    else -> -1.0 to 0.0
                }
            } else {
                val radians = degrees * PI / 180
                sin(radians) to cos(radians)
            }
            return translate(-px, -py)
                .then(Matrix3(doubleArrayOf(cos, -sin, 0.0, sin, cos, 0.0, 0.0, 0.0, 1.0)))
                .then(translate(px, py))
        }

        /**
         * Maps the four points [from] onto the four points [to], each eight floats, x then y:
         * a homography, as Android's setPolyToPoly makes for four points.
         */
        fun polyToPoly(from: FloatArray, to: FloatArray): Matrix3 {
            // h = (a b c d e f g h), with i = 1: two rows of the linear system for each point.
            val a = Array(8) { DoubleArray(9) }
            for (i in 0 until 4) {
                val x = from[i * 2].toDouble()
                val y = from[i * 2 + 1].toDouble()
                val u = to[i * 2].toDouble()
                val v = to[i * 2 + 1].toDouble()
                a[i * 2] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
                a[i * 2 + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
            }
            val h = solve(a)
            return Matrix3(doubleArrayOf(h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7], 1.0))
        }

        /** Solves an augmented 8x9 system by Gaussian elimination with partial pivoting. */
        private fun solve(a: Array<DoubleArray>): DoubleArray {
            val n = a.size
            for (column in 0 until n) {
                var pivot = column
                for (row in column + 1 until n) if (abs(a[row][column]) > abs(a[pivot][column])) pivot = row
                val swap = a[column]; a[column] = a[pivot]; a[pivot] = swap
                val lead = a[column][column]
                require(abs(lead) > 1e-12) { "The corners don't make a quadrilateral" }
                for (row in 0 until n) {
                    if (row == column) continue
                    val factor = a[row][column] / lead
                    if (factor == 0.0) continue
                    for (k in column..n) a[row][k] -= factor * a[column][k]
                }
            }
            return DoubleArray(n) { a[it][n] / a[it][it] }
        }
    }
}

/**
 * Squares up a rectangle photographed at an angle, as camera-view's editor does: the proportions
 * the corners' perspective says it really has, after Zhang and He's whiteboard scanner, taking a
 * phone's usual lens where the corners lean one way only, and a page's or a card's proportions
 * where they come close.
 */
internal object Perspective {
    /** Width over height of the things squared up most often: A4, Letter and a card, each way. */
    private val KNOWN_PROPORTIONS = floatArrayOf(
        210f / 297f, 297f / 210f, 8.5f / 11f, 11f / 8.5f, 85.6f / 54f, 54f / 85.6f,
    )

    /** How close, as a share, proportions must be to a known one to be taken as it. */
    private const val KNOWN_TOLERANCE = 0.025f

    /** The focal length taken where the corners can't fix it, as a share of the longer side. */
    private const val FOCAL_LENGTH = 0.75

    /** The least focal length believed, as a share of the longer side. */
    private const val MIN_FOCAL = 0.2

    /** The most focal length believed, as a share of the longer side. */
    private const val MAX_FOCAL = 5.0

    /** Below this, a vanishing point is taken to be at infinity. */
    private const val EPSILON = 1e-6

    /**
     * The size, in pixels, of the rectangle the [corners] show, in pixels of a picture of a
     * size: as long on each side as the longer of the two sides the picture shows.
     */
    fun outputSize(corners: FloatArray, width: Float, height: Float): Pair<Int, Int> {
        val aspect = knownOr(proportions(corners, width, height))
        val across = max(distance(corners, 0, 1), distance(corners, 3, 2))
        val down = max(distance(corners, 0, 3), distance(corners, 1, 2))
        var outWidth = down * aspect
        var outHeight = down
        if (outWidth < across) {
            outWidth = across
            outHeight = across / aspect
        }
        return max(1L, outWidth.roundToLong()).toInt() to max(1L, outHeight.roundToLong()).toInt()
    }

    /** Width over height of the rectangle the corners show, read from their perspective. */
    fun proportions(corners: FloatArray, width: Float, height: Float): Double {
        val m1 = doubleArrayOf(corners[0].toDouble(), corners[1].toDouble(), 1.0)
        val m2 = doubleArrayOf(corners[2].toDouble(), corners[3].toDouble(), 1.0)
        val m4 = doubleArrayOf(corners[4].toDouble(), corners[5].toDouble(), 1.0)
        val m3 = doubleArrayOf(corners[6].toDouble(), corners[7].toDouble(), 1.0)
        val m1m4 = cross(m1, m4)
        val k2 = dot(m1m4, m3) / dot(cross(m2, m4), m3)
        val k3 = dot(m1m4, m2) / dot(cross(m3, m4), m2)
        val n2 = doubleArrayOf(k2 * m2[0] - m1[0], k2 * m2[1] - m1[1], k2 - 1)
        val n3 = doubleArrayOf(k3 * m3[0] - m1[0], k3 * m3[1] - m1[1], k3 - 1)
        val u0 = width / 2.0
        val v0 = height / 2.0
        val longer = max(width, height).toDouble()
        var focal2 = Double.NaN
        if (abs(n2[2]) > EPSILON && abs(n3[2]) > EPSILON) {
            focal2 = -((n2[0] * n3[0] - (n2[0] * n3[2] + n2[2] * n3[0]) * u0 + n2[2] * n3[2] * u0 * u0) +
                (n2[1] * n3[1] - (n2[1] * n3[2] + n2[2] * n3[1]) * v0 + n2[2] * n3[2] * v0 * v0)) /
                (n2[2] * n3[2])
        }
        if (!(focal2 >= MIN_FOCAL * MIN_FOCAL * longer * longer && focal2 <= MAX_FOCAL * MAX_FOCAL * longer * longer)) {
            focal2 = FOCAL_LENGTH * FOCAL_LENGTH * longer * longer
        }
        val ratio = sqrt(normThroughLens(n2, u0, v0, focal2) / normThroughLens(n3, u0, v0, focal2))
        return if (ratio.isNaN() || ratio.isInfinite() || ratio <= 0) fallback(corners) else ratio
    }

    /** n's squared length once the lens is taken out. */
    private fun normThroughLens(n: DoubleArray, u0: Double, v0: Double, focal2: Double): Double {
        val x = n[0] - u0 * n[2]
        val y = n[1] - v0 * n[2]
        return (x * x + y * y) / focal2 + n[2] * n[2]
    }

    /** The proportions of the sides themselves, for a shape whose perspective can't be read. */
    private fun fallback(corners: FloatArray): Double {
        val across = (distance(corners, 0, 1) + distance(corners, 3, 2)) / 2
        val down = (distance(corners, 0, 3) + distance(corners, 1, 2)) / 2
        return if (down > 0) across / down else 1.0
    }

    /** Proportions taken as a page's or a card's where they come close to one. */
    private fun knownOr(aspect: Double): Double {
        for (known in KNOWN_PROPORTIONS) {
            if (abs(aspect - known) / known < KNOWN_TOLERANCE) return known.toDouble()
        }
        return aspect
    }

    private fun distance(corners: FloatArray, a: Int, b: Int): Double =
        hypot((corners[b * 2] - corners[a * 2]).toDouble(), (corners[b * 2 + 1] - corners[a * 2 + 1]).toDouble())

    private fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0],
    )

    private fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
}
