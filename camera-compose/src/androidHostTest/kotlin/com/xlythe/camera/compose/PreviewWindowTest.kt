package com.xlythe.camera.compose

import android.graphics.ImageFormat
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A frame streamed in another shape than the preview's is cut to what the preview shows, so
 * frame coordinates are the preview's: as Camera2 streams a phone's 4:3 analysis under its 20:9
 * preview.
 */
class PreviewWindowTest {
    @Test
    fun aFrameOfThePreviewsShapeIsWhole() {
        assertEquals(FrameWindow(0, 0, 640, 360), previewWindow(640, 360, Resolution(1920, 1080)))
        assertEquals(FrameWindow(0, 0, 640, 480), previewWindow(640, 480, null))
        // Scaled from the preview's own frames, which rounds its height from 295.9.
        assertEquals(FrameWindow(0, 0, 640, 294), previewWindow(640, 294, Resolution(2336, 1080)))
    }

    @Test
    fun aTallerFrameIsCutToTheMiddleRowsThePreviewShows() {
        // The S25 Ultra's Camera2 analysis under its preview: 4:3 under 20:9.
        assertEquals(FrameWindow(0, 96, 640, 288), previewWindow(640, 480, Resolution(2400, 1080)))
        // The preview's size given upright is the same shape.
        assertEquals(FrameWindow(0, 96, 640, 288), previewWindow(640, 480, Resolution(1080, 2400)))
    }

    @Test
    fun aWiderFrameIsCutToTheMiddleColumnsThePreviewShows() {
        assertEquals(FrameWindow(80, 0, 480, 360), previewWindow(640, 360, Resolution(1440, 1080)))
        // Its edges fall on even pixels, where the colour samples start.
        val odd = previewWindow(642, 360, Resolution(1440, 1080))
        assertEquals(0, odd.left % 2)
        assertEquals(0, odd.width % 2)
    }

    @Test
    fun theCutFramesPixelsAreTheWindowsOwn() {
        val width = 640
        val height = 480
        val window = previewWindow(width, height, Resolution(2400, 1080))
        val reshaper = FrameReshaper(FrameOptions())
        val frame = cameraFrameOf(
            ImageFormat.YUV_420_888, window.width, window.height, 0L,
            planes(width, height).inWindow(window), 90, false, reshaper) { _, size ->
            ByteArray(size)
        }
        assertEquals(640, frame.width)
        assertEquals(288, frame.height)
        val (y, u, v) = frame.planes.map { plane -> ByteArray(plane.size).also(plane::copyTo) }
        val stride = frame.planes[0].rowStride
        val chromaStride = frame.planes[1].rowStride
        for ((x, row) in listOf(0 to 0, 17 to 5, 639 to 287)) {
            assertEquals(lumaAt(x, row + window.top), y[row * stride + x], "Y at $x, $row")
        }
        for ((x, row) in listOf(0 to 0, 9 to 3, 319 to 143)) {
            val at = row * chromaStride + x * 2
            assertEquals(chromaAt(x, row + window.top / 2, U), u[at], "U at $x, $row")
            assertEquals(chromaAt(x, row + window.top / 2, V), v[at], "V at $x, $row")
        }
    }

    @Test
    fun aCutFrameConvertsFromItsWindow() {
        val width = 640
        val height = 480
        val window = previewWindow(width, height, Resolution(2400, 1080))
        val reshaper = FrameReshaper(FrameOptions(FrameFormat.BGRA_8888))
        val frame = cameraFrameOf(
            ImageFormat.YUV_420_888, window.width, window.height, 0L,
            planes(width, height).inWindow(window), 90, false, reshaper) { _, size ->
            ByteArray(size)
        }
        assertEquals(640 to 288, frame.width to frame.height)
        val plane = frame.planes.single()
        val pixels = ByteArray(plane.size).also(plane::copyTo)
        // Each pixel converts as the same pixel of the whole frame does.
        val whole = cameraFrameOf(
            ImageFormat.YUV_420_888, width, height, 0L, planes(width, height), 90, false,
            FrameReshaper(FrameOptions(FrameFormat.BGRA_8888))) { _, size -> ByteArray(size) }
        val wholePlane = whole.planes.single()
        val wholePixels = ByteArray(wholePlane.size).also(wholePlane::copyTo)
        for ((x, row) in listOf(0 to 0, 101 to 77, 639 to 287)) {
            for (channel in 0 until 4) {
                assertEquals(
                    wholePixels[(row + window.top) * wholePlane.rowStride + x * 4 + channel],
                    pixels[row * plane.rowStride + x * 4 + channel], "$x, $row, $channel")
            }
        }
    }

    /** A frame's planes as a phone streams them: padded rows, U and V interleaved, as NV21. */
    private fun planes(width: Int, height: Int): List<YuvPlane> {
        val stride = width + PADDING
        val y = ByteBuffer.allocateDirect(stride * (height - 1) + width)
        for (row in 0 until height) {
            for (x in 0 until width) y.put(row * stride + x, lumaAt(x, row))
        }
        val chroma = ByteBuffer.allocateDirect(stride * (height / 2 - 1) + width)
        for (row in 0 until height / 2) {
            for (x in 0 until width / 2) {
                chroma.put(row * stride + x * 2, chromaAt(x, row, V))
                chroma.put(row * stride + x * 2 + 1, chromaAt(x, row, U))
            }
        }
        val v = chroma.duplicate().apply { limit(capacity() - 1) }.slice()
        val u = chroma.duplicate().apply { position(1) }.slice()
        return listOf(YuvPlane(y, stride, 1), YuvPlane(u, stride, 2), YuvPlane(v, stride, 2))
    }

    /** Each pixel's brightness, which tells it from its neighbours. */
    private fun lumaAt(x: Int, y: Int): Byte = (x * 7 + y * 13).toByte()

    /** Each colour sample, which tells it from its neighbours and from the other plane's. */
    private fun chromaAt(x: Int, y: Int, plane: Int): Byte = (x * 5 + y * 11 + plane).toByte()

    private companion object {
        /** The junk after each row, as a phone's camera pads rows. */
        const val PADDING = 64

        /** The U plane's offset in [chromaAt]. */
        const val U = 0

        /** The V plane's offset in [chromaAt]. */
        const val V = 100
    }
}
