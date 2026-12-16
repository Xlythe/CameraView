package com.xlythe.camera.compose.photo

import com.xlythe.camera.compose.ArrayPlaneData
import com.xlythe.camera.compose.CameraFrame
import com.xlythe.camera.compose.FrameFormat
import com.xlythe.camera.compose.FramePlane
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * A known wide scene on a cylinder around a camera, and the frames a camera turning on the spot
 * inside it would see, so a stitched panorama can be held against the scene it was made from.
 *
 * The scene is [width] by [height] RGB pixels, [focal] pixels to a radian around the cylinder,
 * which runs across it, or down it for a camera turning up and down: rectangles of every size and
 * colour over a gentle gradient, with no repeat a match could mistake for another.
 */
internal class SyntheticPan(
    /** The scene's width, around the cylinder. */
    val width: Int,
    /** The scene's height. */
    val height: Int,
    /** The cylinder's radius, which is the frames' focal length, in pixels. */
    val focal: Double,
    /** Whether the scene goes all the way round, so its right edge meets its left. */
    private val wraps: Boolean = false,
    seed: Int = 7,
) {
    /** The scene's pixels, RGB, [width] to a row. */
    val scene = IntArray(width * height)

    init {
        val random = Random(seed)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val r = 90 + (60 * sin(x * 0.013)).toInt() + y * 40 / height
                val g = 110 + (50 * sin(y * 0.021 + x * 0.004)).toInt()
                val b = 120 + (40 * sin((x + y) * 0.009)).toInt()
                scene[y * width + x] = rgb(r, g, b)
            }
        }
        repeat(width * height / 220) {
            val w = 3 + random.nextInt(40)
            val h = 3 + random.nextInt(30)
            val left = random.nextInt(width)
            val top = random.nextInt(height)
            val colour = rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256))
            for (y in top until min(height, top + h)) {
                for (x in left until min(width, left + w)) scene[y * width + x] = colour
            }
        }
        // Soften the edges a touch, as a lens does, so resampling stays close to the scene.
        val soft = IntArray(scene.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var r = 0
                var g = 0
                var b = 0
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val p = scene[min(height - 1, max(0, y + dy)) * width + min(width - 1, max(0, x + dx))]
                        val weight = (2 - abs(dx)) * (2 - abs(dy))
                        r += ((p shr 16) and 0xFF) * weight
                        g += ((p shr 8) and 0xFF) * weight
                        b += (p and 0xFF) * weight
                    }
                }
                soft[y * width + x] = rgb(r / 16, g / 16, b / 16)
            }
        }
        soft.copyInto(scene)
    }

    /** The angle of view across a frame's longer side, [frameLong] pixels, in degrees. */
    fun fieldOfView(frameLong: Int): Float = (2 * atan(frameLong / 2.0 / focal) * 180 / PI).toFloat()

    /**
     * What a camera sees, upright, [frameWidth] by [frameHeight], turned [yaw] radians from the
     * scene's left edge and [lift] pixels down from its middle, as RGB, [frameWidth] to a row.
     * With [down], the camera turns up and down instead, about a level axis, down the scene from
     * its top, and [lift] is to the right.
     */
    fun view(frameWidth: Int, frameHeight: Int, yaw: Double, lift: Double, down: Boolean = false): IntArray {
        val out = IntArray(frameWidth * frameHeight)
        val cx = (frameWidth - 1) / 2.0
        val cy = (frameHeight - 1) / 2.0
        for (y in 0 until frameHeight) {
            for (x in 0 until frameWidth) {
                val along = if (down) y - cy else x - cx
                val across = if (down) x - cx else y - cy
                val theta = yaw + atan(along / focal)
                val h = across / sqrt(along * along + focal * focal)
                val sceneAlong = theta * focal
                val sceneAcross = ((if (down) width else height) - 1) / 2.0 + h * focal + lift
                out[y * frameWidth + x] = if (down) sample(sceneAcross, sceneAlong) else sample(sceneAlong, sceneAcross)
            }
        }
        return out
    }

    /** The scene at [x], [y], bilinear; black outside it. */
    fun sample(across: Double, y: Double): Int {
        val x = if (wraps) ((across % width) + width) % width else across
        if (x < 0 || y < 0 || x > width - 1 || y > height - 1) return rgb(0, 0, 0)
        val x0 = min(floor(x).toInt(), width - 2)
        val y0 = min(floor(y).toInt(), height - 2)
        val fx = x - x0
        val fy = y - y0
        var out = 0
        for (shift in intArrayOf(16, 8, 0)) {
            fun at(xx: Int, yy: Int) = (scene[yy * width + xx] shr shift) and 0xFF
            val top = at(x0, y0) * (1 - fx) + at(x0 + 1, y0) * fx
            val bottom = at(x0, y0 + 1) * (1 - fx) + at(x0 + 1, y0 + 1) * fx
            out = out or ((top * (1 - fy) + bottom * fy).roundToInt() shl shift)
        }
        return out or OPAQUE
    }

    companion object {
        /** An opaque alpha. */
        private const val OPAQUE = -0x1000000

        fun rgb(r: Int, g: Int, b: Int): Int =
            OPAQUE or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

        /**
         * [upright], [width] by [height] RGB, as a YUV camera frame whose buffer stands upright
         * once turned clockwise by [rotation] and then mirrored where [mirrored] says, its
         * brightness times [gain], taken at [nanos].
         */
        fun frame(
            upright: IntArray,
            width: Int,
            height: Int,
            rotation: Int = 0,
            mirrored: Boolean = false,
            gain: Double = 1.0,
            nanos: Long = 0L,
        ): CameraFrame {
            val turned = rotation == 90 || rotation == 270
            val bw = if (turned) height else width
            val bh = if (turned) width else height
            val y = ByteArray(bw * bh)
            val u = ByteArray((bw / 2) * (bh / 2))
            val v = ByteArray((bw / 2) * (bh / 2))
            for (by in 0 until bh) {
                for (bx in 0 until bw) {
                    // Where this buffer pixel lands once turned and mirrored upright.
                    var ux: Int
                    val uy: Int
                    when (rotation) {
                        90 -> { ux = bh - 1 - by; uy = bx }
                        180 -> { ux = bw - 1 - bx; uy = bh - 1 - by }
                        270 -> { ux = by; uy = bw - 1 - bx }
                        else -> { ux = bx; uy = by }
                    }
                    if (mirrored) ux = width - 1 - ux
                    val p = upright[uy * width + ux]
                    val r = ((p shr 16) and 0xFF) * gain
                    val g = ((p shr 8) and 0xFF) * gain
                    val b = (p and 0xFF) * gain
                    val luma = 0.299 * r + 0.587 * g + 0.114 * b
                    y[by * bw + bx] = luma.roundToInt().coerceIn(0, 255).toByte()
                    if (bx % 2 == 0 && by % 2 == 0) {
                        val at = (by / 2) * (bw / 2) + bx / 2
                        u[at] = (128 - 0.168736 * r - 0.331264 * g + 0.5 * b).roundToInt().coerceIn(0, 255).toByte()
                        v[at] = (128 + 0.5 * r - 0.418688 * g - 0.081312 * b).roundToInt().coerceIn(0, 255).toByte()
                    }
                }
            }
            return CameraFrame(
                bw, bh, FrameFormat.YUV_420,
                listOf(
                    FramePlane(bw, 1, ArrayPlaneData(y)),
                    FramePlane(bw / 2, 1, ArrayPlaneData(u)),
                    FramePlane(bw / 2, 1, ArrayPlaneData(v)),
                ),
                rotation, mirrored, nanos)
        }
    }
}

/**
 * How a stitched panorama sits against the scene it was made from, and how far its brightness
 * differs there, which is what a misplaced frame shows as: the colour of a camera's frames is
 * kept at a quarter of the pixels, so it differs at every edge however well the frames are placed.
 */
internal class Fit(
    /** The scene's column of the panorama's first. */
    val left: Int,
    /** The scene's row of the panorama's first. */
    val top: Int,
    /** The mean difference in brightness, out of 255. */
    val meanError: Double,
    /** The mean difference in brightness of each column along the turn, out of 255. */
    val columnErrors: DoubleArray,
    /** The mean difference of each colour channel, out of 255. */
    val colourError: Double,
) {
    override fun toString(): String =
        "Fit(at $left,$top, mean ${round(meanError)}, worst column ${round(columnErrors.maxOrNull() ?: 0.0)}, " +
            "colour ${round(colourError)})"

    private fun round(value: Double) = (value * 100).roundToInt() / 100.0

    companion object {
        /**
         * Where [picture] sits in [pan]'s scene, searched within [radius] of [left], [top], and
         * how far it differs there, every pixel counted, by column along [down] the picture where
         * it runs down, and across it otherwise.
         */
        fun of(picture: ArgbPicture, pan: SyntheticPan, left: Int, top: Int, radius: Int, down: Boolean = false): Fit {
            // Every third position, on every fifth pixel.
            var bestX = left
            var bestY = top
            var best = Double.MAX_VALUE
            for (dy in -radius..radius step 3) {
                for (dx in -radius..radius step 3) {
                    val error = error(picture, pan, (left + dx).toDouble(), (top + dy).toDouble(), 5)
                    if (error < best) {
                        best = error
                        bestX = left + dx
                        bestY = top + dy
                    }
                }
            }
            // Then every position near the best.
            val coarseX = bestX
            val coarseY = bestY
            best = Double.MAX_VALUE
            for (dy in -2..2) {
                for (dx in -2..2) {
                    val error = error(picture, pan, (coarseX + dx).toDouble(), (coarseY + dy).toDouble(), 2)
                    if (error < best) {
                        best = error
                        bestX = coarseX + dx
                        bestY = coarseY + dy
                    }
                }
            }
            // The panorama's pixels needn't fall on the scene's: a fraction of a pixel either way,
            // the scene sampled between its pixels.
            var shiftX = 0.0
            var shiftY = 0.0
            best = Double.MAX_VALUE
            for (fy in -2..2) {
                for (fx in -2..2) {
                    val error = error(picture, pan, bestX + fx / 4.0, bestY + fy / 4.0, 2)
                    if (error < best) {
                        best = error
                        shiftX = fx / 4.0
                        shiftY = fy / 4.0
                    }
                }
            }
            val columns = if (down) picture.height else picture.width
            val rows = if (down) picture.width else picture.height
            val columnErrors = DoubleArray(columns)
            var total = 0.0
            var colour = 0.0
            for (c in 0 until columns) {
                var sum = 0.0
                for (r in 0 until rows) {
                    val x = if (down) r else c
                    val y = if (down) c else r
                    val p = picture.pixels[y * picture.width + x]
                    val s = pan.sample(bestX + shiftX + x, bestY + shiftY + y)
                    sum += abs(luma(p) - luma(s))
                    colour += channels(p, s)
                }
                columnErrors[c] = sum / rows
                total += sum
            }
            return Fit(bestX, bestY, total / (columns * rows), columnErrors, colour / (columns * rows))
        }

        /** The mean brightness difference where [picture]'s first pixel sits at [left], [top], every [step]th. */
        private fun error(picture: ArgbPicture, pan: SyntheticPan, left: Double, top: Double, step: Int): Double {
            if (left < 0 || top < 0 || left + picture.width > pan.width - 1 || top + picture.height > pan.height - 1) {
                return Double.MAX_VALUE
            }
            var sum = 0.0
            var count = 0
            for (y in 0 until picture.height step step) {
                for (x in 0 until picture.width step step) {
                    sum += abs(luma(picture.pixels[y * picture.width + x]) - luma(pan.sample(left + x, top + y)))
                    count++
                }
            }
            return sum / count
        }

        /** BT.601 brightness. */
        private fun luma(p: Int): Double =
            0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) + 0.114 * (p and 0xFF)

        /** The mean of the channels' absolute differences. */
        private fun channels(a: Int, b: Int): Double =
            (abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) +
                abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) +
                abs((a and 0xFF) - (b and 0xFF))) / 3.0
    }
}
