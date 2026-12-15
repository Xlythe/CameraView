package com.xlythe.camera.compose

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FramePixelsTest {
    @Test
    fun aFrameFitsItsLongerSideAndKeepsItsShape() {
        assertEquals(640 to 480, FramePixels.fitted(640, 480, null))
        assertEquals(640 to 480, FramePixels.fitted(640, 480, 640))
        assertEquals(640 to 360, FramePixels.fitted(1920, 1080, 640))
        assertEquals(360 to 640, FramePixels.fitted(1080, 1920, 640))
        // Even, for YUV's halves.
        assertEquals(320 to 180, FramePixels.fitted(1921, 1081, 320))
    }

    @Test
    fun paddedSemiPlanarYuvBecomesBgra() {
        // 4x2, rows padded to 8 bytes, U and V interleaved as phones and iOS stream them.
        val frame = yuvFixture(width = 4, height = 2, rowPadding = 4, interleaved = true)
        val bgra = ByteArray(4 * 2 * 4)
        FramePixels.toBgra(FrameFormat.YUV_420, frame, 4, 2, 4, 2, bgra)
        assertPixel(RED, bgra, 0)
        assertPixel(RED, bgra, 1)
        assertPixel(BLUE, bgra, 2)
        assertPixel(BLUE, bgra, 3)
        assertPixel(RED, bgra, 4)
        assertPixel(BLUE, bgra, 7)
    }

    @Test
    fun paddedPlanarYuvBecomesBgra() {
        val frame = yuvFixture(width = 4, height = 2, rowPadding = 12, interleaved = false)
        val bgra = ByteArray(4 * 2 * 4)
        FramePixels.toBgra(FrameFormat.YUV_420, frame, 4, 2, 4, 2, bgra)
        assertPixel(RED, bgra, 0)
        assertPixel(BLUE, bgra, 3)
    }

    @Test
    fun paddedBgraBecomesYuvAndBack() {
        // 4x2, red on the left half and blue on the right, rows padded to 20 bytes.
        val rowStride = 20
        val bytes = ByteArray(rowStride * 2) { PADDING }
        for (y in 0 until 2) for (x in 0 until 4) {
            val (r, g, b) = if (x < 2) RED else BLUE
            val at = y * rowStride + x * 4
            bytes[at] = b.toByte()
            bytes[at + 1] = g.toByte()
            bytes[at + 2] = r.toByte()
            bytes[at + 3] = -1
        }
        val luma = ByteArray(8)
        val u = ByteArray(2)
        val v = ByteArray(2)
        FramePixels.toYuv(
            FrameFormat.BGRA_8888, listOf(PlaneBytes(bytes, 0, rowStride, 4)), 4, 2, 4, 2,
            luma, u, v)
        val back = ByteArray(4 * 2 * 4)
        FramePixels.toBgra(
            FrameFormat.YUV_420,
            listOf(PlaneBytes(luma, 0, 4, 1), PlaneBytes(u, 0, 2, 1), PlaneBytes(v, 0, 2, 1)),
            4, 2, 4, 2, back)
        assertPixel(RED, back, 0)
        assertPixel(RED, back, 5)
        assertPixel(BLUE, back, 2)
        assertPixel(BLUE, back, 7)
    }

    @Test
    fun scalingTakesTheNearestPixelAndLeavesPaddingAlone() {
        val frame = yuvFixture(width = 8, height = 4, rowPadding = 8, interleaved = true)
        val bgra = ByteArray(4 * 2 * 4)
        FramePixels.toBgra(FrameFormat.YUV_420, frame, 8, 4, 4, 2, bgra)
        assertPixel(RED, bgra, 0)
        assertPixel(RED, bgra, 1)
        assertPixel(BLUE, bgra, 2)
        assertPixel(BLUE, bgra, 7)
        val luma = ByteArray(8)
        val u = ByteArray(2)
        val v = ByteArray(2)
        FramePixels.toYuv(FrameFormat.YUV_420, frame, 8, 4, 4, 2, luma, u, v)
        assertEquals(RED_YUV.first, luma[0].toInt() and 0xFF)
        assertEquals(BLUE_YUV.first, luma[3].toInt() and 0xFF)
        assertEquals(RED_YUV.second, u[0].toInt() and 0xFF)
        assertEquals(BLUE_YUV.third, v[1].toInt() and 0xFF)
    }

    @Test
    fun aReshapedFrameHasNoPaddingAndKeepsItsGeometry() {
        val reshaper = FrameReshaper(FrameOptions(FrameFormat.BGRA_8888, maxDimension = 4))
        val frame = yuvFixture(width = 8, height = 4, rowPadding = 8, interleaved = true)
        assertTrue(reshaper.needsWork(FrameFormat.YUV_420, 8, 4))
        val shaped = reshaper.reshape(FrameFormat.YUV_420, frame, 8, 4, 270, true, 42)
        assertEquals(4, shaped.width)
        assertEquals(2, shaped.height)
        assertEquals(FrameFormat.BGRA_8888, shaped.format)
        assertEquals(270, shaped.rotationDegrees)
        assertTrue(shaped.mirrored)
        assertEquals(42, shaped.timestampNanos)
        val plane = shaped.planes.single()
        assertEquals(16, plane.rowStride)
        assertEquals(4, plane.pixelStride)
        val bytes = ByteArray(plane.size)
        plane.copyTo(bytes)
        assertPixel(BLUE, bytes, 3)
        shaped.invalidate()
        assertFailsWith<IllegalStateException> { shaped.planes }
        assertFailsWith<IllegalStateException> { plane.copyTo(bytes) }
    }

    @Test
    fun aFrameAlreadyAsAskedNeedsNoWork() {
        val reshaper = FrameReshaper(FrameOptions(FrameFormat.YUV_420, maxDimension = 640))
        assertTrue(!reshaper.needsWork(FrameFormat.YUV_420, 640, 480))
        assertTrue(reshaper.needsWork(FrameFormat.BGRA_8888, 640, 480))
        assertTrue(reshaper.needsWork(FrameFormat.YUV_420, 1280, 720))
    }

    /**
     * A [width] by [height] YUV frame, red on the left half and blue on the right, its rows
     * padded by [rowPadding] bytes of junk; U and V interleaved in one buffer, or apart.
     */
    private fun yuvFixture(
        width: Int,
        height: Int,
        rowPadding: Int,
        interleaved: Boolean,
    ): List<PlaneBytes> {
        val lumaStride = width + rowPadding
        val luma = ByteArray(lumaStride * height) { PADDING }
        for (y in 0 until height) for (x in 0 until width) {
            luma[y * lumaStride + x] = (if (x < width / 2) RED_YUV else BLUE_YUV).first.toByte()
        }
        val chromaWidth = width / 2
        val chromaHeight = height / 2
        if (interleaved) {
            val stride = width + rowPadding
            val uv = ByteArray(stride * chromaHeight) { PADDING }
            for (y in 0 until chromaHeight) for (x in 0 until chromaWidth) {
                val colour = if (x < chromaWidth / 2) RED_YUV else BLUE_YUV
                uv[y * stride + 2 * x] = colour.second.toByte()
                uv[y * stride + 2 * x + 1] = colour.third.toByte()
            }
            return listOf(
                PlaneBytes(luma, 0, lumaStride, 1),
                PlaneBytes(uv, 0, stride, 2),
                PlaneBytes(uv, 1, stride, 2),
            )
        }
        val stride = chromaWidth + rowPadding
        val u = ByteArray(stride * chromaHeight) { PADDING }
        val v = ByteArray(stride * chromaHeight) { PADDING }
        for (y in 0 until chromaHeight) for (x in 0 until chromaWidth) {
            val colour = if (x < chromaWidth / 2) RED_YUV else BLUE_YUV
            u[y * stride + x] = colour.second.toByte()
            v[y * stride + x] = colour.third.toByte()
        }
        return listOf(
            PlaneBytes(luma, 0, lumaStride, 1),
            PlaneBytes(u, 0, stride, 1),
            PlaneBytes(v, 0, stride, 1),
        )
    }

    /** Asserts that pixel [index] of BGRA [bytes] is [colour], give or take rounding. */
    private fun assertPixel(colour: Triple<Int, Int, Int>, bytes: ByteArray, index: Int) {
        val at = index * 4
        val actual = Triple(
            bytes[at + 2].toInt() and 0xFF, bytes[at + 1].toInt() and 0xFF,
            bytes[at].toInt() and 0xFF)
        assertTrue(
            abs(actual.first - colour.first) <= 2 && abs(actual.second - colour.second) <= 2 &&
                abs(actual.third - colour.third) <= 2,
            "pixel $index is $actual, not $colour")
        assertEquals(-1, bytes[at + 3].toInt(), "pixel $index is opaque")
    }

    private companion object {
        /** Bytes no plane's sample should ever be read from. */
        const val PADDING: Byte = 0x55

        /** A red, in RGB. */
        val RED = Triple(220, 30, 40)

        /** A blue, in RGB. */
        val BLUE = Triple(20, 60, 200)

        /** [RED] in full-range BT.601 Y, U and V. */
        val RED_YUV = yuv(RED)

        /** [BLUE] in full-range BT.601 Y, U and V. */
        val BLUE_YUV = yuv(BLUE)

        fun yuv(rgb: Triple<Int, Int, Int>): Triple<Int, Int, Int> {
            val (r, g, b) = rgb
            val y = 0.299 * r + 0.587 * g + 0.114 * b
            val u = -0.168736 * r - 0.331264 * g + 0.5 * b + 128
            val v = 0.5 * r - 0.418688 * g - 0.081312 * b + 128
            return Triple(
                kotlin.math.round(y).toInt(), kotlin.math.round(u).toInt(),
                kotlin.math.round(v).toInt())
        }
    }
}
