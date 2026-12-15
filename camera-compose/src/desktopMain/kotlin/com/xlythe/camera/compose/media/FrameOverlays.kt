package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.Affine
import com.xlythe.camera.compose.CameraOverlay
import com.xlythe.camera.compose.readPixels
import java.nio.ByteBuffer
import java.util.stream.IntStream
import kotlin.math.ceil
import kotlin.math.floor

/**
 * An overlay ready to draw over BGRA frames on the CPU: its picture's pixels, premultiplied, read
 * as it's made, and the picture as it lands on a frame, worked out again only when the frame's
 * size or the overlay's place on it changes, so each frame only blends it in.
 */
internal class PreparedOverlay(
    /** The overlay. */
    val overlay: CameraOverlay,
) {
    /** Its picture's width. */
    private val width = overlay.image.width

    /** Its picture's height. */
    private val height = overlay.image.height

    /** Its picture's pixels, premultiplied BGRA, row by row from the top left. */
    private val bgra = overlay.readPixels().premultipliedBgra()

    /**
     * The picture as it last landed, or null before the first frame. Replaced whole, so a stream
     * drawing it at another size only works its own out again.
     */
    @Volatile
    private var landed: Landed? = null

    /** Each core's row of bytes, read from the frame in one go and written back in one. */
    private val rows = ThreadLocal<ByteArray>()

    /**
     * Draws the picture over [height] rows of [width] BGRA pixels in [target], [stride] bytes
     * apart, where [placement] puts it: a map from a point of the picture, (0, 0) at its top left
     * to (1, 1) at its bottom right, to the frame's pixels. Each pixel the picture covers takes
     * the picture read between its own pixels, as a GPU reads a texture, at the overlay's alpha,
     * over what the frame holds. The rows are shared out among the cores. Any thread.
     */
    fun draw(target: ByteBuffer, stride: Int, width: Int, height: Int, placement: Affine) {
        val landed = landed?.takeIf { it.isFor(placement, width, height) }
            ?: land(placement, width, height)?.also { landed = it }
            ?: return
        val across = landed.right - landed.left
        val rowCount = landed.bottom - landed.top
        val bands = minOf(rowCount, BANDS_PER_CORE * Runtime.getRuntime().availableProcessors())
        IntStream.range(0, bands).parallel().forEach { band ->
            val length = across * FrameGrade.BYTES_PER_PIXEL
            val row = rows.get()?.takeIf { it.size >= length } ?: ByteArray(length).also(rows::set)
            val picture = landed.bgra
            for (y in landed.top + rowCount * band / bands until landed.top + rowCount * (band + 1) / bands) {
                val at = y * stride + landed.left * FrameGrade.BYTES_PER_PIXEL
                target.get(at, row, 0, length)
                var from = (y - landed.top) * length
                var to = 0
                while (to < length) {
                    val a = picture[from + 3].toInt() and 0xFF
                    if (a == 0xFF) {
                        row[to] = picture[from]
                        row[to + 1] = picture[from + 1]
                        row[to + 2] = picture[from + 2]
                    } else if (a != 0) {
                        val keep = 0xFF - a
                        for (c in 0 until 3) {
                            val under = row[to + c].toInt() and 0xFF
                            val over = picture[from + c].toInt() and 0xFF
                            row[to + c] = minOf(0xFF, over + (under * keep + 127) / 0xFF).toByte()
                        }
                    }
                    from += FrameGrade.BYTES_PER_PIXEL
                    to += FrameGrade.BYTES_PER_PIXEL
                }
                target.put(at, row, 0, length)
            }
        }
    }

    /**
     * The picture as [placement] lands it on a [width] x [height] frame: each frame pixel it
     * covers, premultiplied at the overlay's alpha, or null where it covers none.
     */
    private fun land(placement: Affine, width: Int, height: Int): Landed? {
        val inverse = placement.inverse() ?: return null
        val corners = listOf(0.0 to 0.0, 1.0 to 0.0, 0.0 to 1.0, 1.0 to 1.0)
        val left = maxOf(0, floor(corners.minOf { (u, v) -> placement.mapX(u, v) }).toInt())
        val right = minOf(width, ceil(corners.maxOf { (u, v) -> placement.mapX(u, v) }).toInt())
        val top = maxOf(0, floor(corners.minOf { (u, v) -> placement.mapY(u, v) }).toInt())
        val bottom = minOf(height, ceil(corners.maxOf { (u, v) -> placement.mapY(u, v) }).toInt())
        if (left >= right || top >= bottom) return null
        val across = right - left
        val out = ByteArray(across * (bottom - top) * FrameGrade.BYTES_PER_PIXEL)
        val alpha = overlay.alpha
        IntStream.range(top, bottom).parallel().forEach { y ->
            for (x in left until right) {
                // The middle of the frame's pixel, on the picture.
                val u = inverse.mapX(x + 0.5, y + 0.5)
                val v = inverse.mapY(x + 0.5, y + 0.5)
                if (u < 0.0 || u >= 1.0 || v < 0.0 || v >= 1.0) continue
                val at = ((y - top) * across + x - left) * FrameGrade.BYTES_PER_PIXEL
                sample(out, at, u * this.width - 0.5, v * this.height - 0.5, alpha)
            }
        }
        return Landed(placement, width, height, left, top, right, bottom, out)
    }

    /**
     * The picture at ([px], [py]) in its own pixels, read between the four around it with its
     * edges held, at [alpha], into the BGRA pixel at [at] in [out].
     */
    private fun sample(out: ByteArray, at: Int, px: Double, py: Double, alpha: Float) {
        val x0 = floor(px).toInt()
        val y0 = floor(py).toInt()
        val fx = (px - x0).toFloat()
        val fy = (py - y0).toFloat()
        val left = x0.coerceIn(0, width - 1)
        val right = (x0 + 1).coerceIn(0, width - 1)
        val top = y0.coerceIn(0, height - 1)
        val bottom = (y0 + 1).coerceIn(0, height - 1)
        for (channel in 0 until FrameGrade.BYTES_PER_PIXEL) {
            val c00 = level(left, top, channel)
            val c10 = level(right, top, channel)
            val c01 = level(left, bottom, channel)
            val c11 = level(right, bottom, channel)
            val upper = c00 + (c10 - c00) * fx
            val lower = c01 + (c11 - c01) * fx
            out[at + channel] = FrameGrade.toLevel((upper + (lower - upper) * fy) * alpha / 255f)
        }
    }

    /** One channel of one of the picture's pixels, from 0 to 255. */
    private fun level(x: Int, y: Int, channel: Int): Float =
        (bgra[(y * width + x) * FrameGrade.BYTES_PER_PIXEL + channel].toInt() and 0xFF).toFloat()

    /**
     * The picture as it lands on a frame: the frame pixels from ([left], [top]) to ([right],
     * [bottom]), exclusive, as premultiplied BGRA rows in [bgra], for [placement] on a [width] x
     * [height] frame.
     */
    private class Landed(
        /** Where it was placed. */
        val placement: Affine,
        /** The frame's width. */
        val width: Int,
        /** The frame's height. */
        val height: Int,
        /** The first column it covers. */
        val left: Int,
        /** The first row it covers. */
        val top: Int,
        /** The column past the last it covers. */
        val right: Int,
        /** The row past the last it covers. */
        val bottom: Int,
        /** Its pixels, row by row. */
        val bgra: ByteArray,
    ) {
        /** Whether it's [placement] on a [width] x [height] frame. */
        fun isFor(placement: Affine, width: Int, height: Int): Boolean =
            width == this.width && height == this.height && placement.a == this.placement.a &&
                placement.b == this.placement.b && placement.c == this.placement.c &&
                placement.d == this.placement.d && placement.tx == this.placement.tx &&
                placement.ty == this.placement.ty
    }

    private companion object {
        /** Bands of rows for each core, so a core that's busy elsewhere holds up only a few. */
        const val BANDS_PER_CORE = 4
    }
}
