package com.xlythe.camera.compose.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.xlythe.camera.compose.PreviewGeometry
import com.xlythe.camera.compose.Resolution
import com.xlythe.camera.compose.previewTransform
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The desktop preview's frames and drawing: frames copied once and dropped rather than queued,
 * and drawn exactly where the shared [previewTransform] places them, rendered by Compose and
 * Skia as a window would.
 */
class DesktopPreviewTest {
    @Test
    fun aReplacedFrameIsReleasedAndTheShownOneStaysUntilTheNextIsDrawn() {
        val queue = FrameQueue()
        val (a, b, c, d) = List(4) { frame(8, 8) }

        queue.offer(a)
        queue.offer(b)
        assertTrue(a.image.isClosed, "replaced before it was drawn")
        assertSame(b, queue.current())
        queue.offer(c)
        assertFalse(b.image.isClosed, "on screen until the next is drawn")
        assertSame(c, queue.current())
        assertTrue(b.image.isClosed)
        assertSame(c, queue.current(), "drawing again shows the same frame")

        queue.close()
        assertTrue(c.image.isClosed)
        queue.offer(d)
        assertTrue(d.image.isClosed, "a frame after the close is released at once")
        assertEquals(null, queue.current())
        assertEquals(3, queue.stats.received.get())
        assertEquals(1, queue.stats.dropped.get())
        assertEquals(2, queue.stats.drawn.get())
    }

    @Test
    fun aFrameIsCopiedFromItsRowsWhateverTheirStride() {
        val width = 5
        val height = 3
        val stride = width * 4 + 12
        val source = Memory((stride * height).toLong())
        for (y in 0 until height) for (x in 0 until width) {
            // B, G, R, A.
            source.write((y * stride + x * 4).toLong(), byteArrayOf(x.toByte(), y.toByte(), 0x80.toByte(), -1), 0, 4)
        }

        val frame = PreviewFrame.copyOf(Pointer.nativeValue(source), stride, width, height)
        source.clear()

        for (y in 0 until height) for (x in 0 until width) {
            assertEquals(0xff800000.toInt() or (y shl 8) or x, frame.image.pixel(x, y), "($x, $y)")
        }
        frame.close()
    }

    @Test
    fun framesAreDrawnWhereThePreviewTransformPlacesThem() {
        val cases = listOf(
            Case(320, 180, ContentScale.Crop, Alignment.Center, mirrored = false),
            Case(200, 300, ContentScale.Crop, Alignment.Center, mirrored = false),
            Case(200, 300, ContentScale.Crop, Alignment.Center, mirrored = true),
            Case(200, 300, ContentScale.Fit, Alignment.Center, mirrored = true),
            Case(300, 120, ContentScale.Fit, Alignment.BottomEnd, mirrored = false),
            Case(97, 211, ContentScale.FillBounds, Alignment.Center, mirrored = true),
        )
        for (case in cases) {
            val geometry = PreviewGeometry(Resolution(FRAME_WIDTH, FRAME_HEIGHT), 0, case.mirrored)
            val transform = assertNotNull(previewTransform(
                geometry, Size(case.width.toFloat(), case.height.toFloat()), case.scale, case.alignment,
                LayoutDirection.Ltr))
            val preview = DesktopPreview(case.mirrored)
            preview.frames.offer(PreviewFrame(pattern()))
            val scene = ImageComposeScene(case.width, case.height, Density(1f)) {
                preview.Content(transform, Modifier.fillMaxSize())
            }
            val rendered = try {
                Snapshot.sendApplyNotifications()
                scene.render()
            } finally {
                scene.close()
            }
            val toBuffer = assertNotNull(transform.viewToBuffer)
            var checked = 0
            for (y in 1 until case.height step 5) for (x in 1 until case.width step 5) {
                val bx = toBuffer.mapX(x + 0.5, y + 0.5)
                val by = toBuffer.mapY(x + 0.5, y + 0.5)
                val pixel = rendered.pixel(x, y)
                val expected = patternAt(bx, by) ?: continue
                checked++
                assertEquals(argb(expected), argb(pixel), "$case at ($x, $y), frame ($bx, $by)")
            }
            assertTrue(checked > 100, "$case checked $checked pixels")
            preview.close()
            rendered.close()
        }
    }

    /** One placement to check. */
    private data class Case(
        val width: Int,
        val height: Int,
        val scale: ContentScale,
        val alignment: Alignment,
        val mirrored: Boolean,
    )

    private companion object {
        /** The pattern's width. */
        const val FRAME_WIDTH = 160

        /** The pattern's height. */
        const val FRAME_HEIGHT = 90

        /** How far from an edge of the pattern a sample must be to have one colour. */
        const val MARGIN = 1.5

        const val GREEN = 0xff00ff00.toInt()
        const val RED = 0xffff0000.toInt()
        const val BLUE = 0xff0000ff.toInt()

        /** Nothing drawn. */
        const val CLEAR = 0

        /** A frame that tells left from right and top from bottom: a green band along the top. */
        fun pattern(): Image {
            val bytes = ByteArray(FRAME_WIDTH * FRAME_HEIGHT * 4)
            for (y in 0 until FRAME_HEIGHT) for (x in 0 until FRAME_WIDTH) {
                val color = colourAt(x + 0.5, y + 0.5)
                val at = (y * FRAME_WIDTH + x) * 4
                bytes[at] = (color and 0xff).toByte()
                bytes[at + 1] = (color ushr 8 and 0xff).toByte()
                bytes[at + 2] = (color ushr 16 and 0xff).toByte()
                bytes[at + 3] = -1
            }
            return Image.makeRaster(
                ImageInfo(FRAME_WIDTH, FRAME_HEIGHT, ColorType.BGRA_8888, ColorAlphaType.OPAQUE),
                bytes, FRAME_WIDTH * 4)
        }

        /**
         * The pattern's colour at buffer point ([x], [y]), [CLEAR] outside it, or null within
         * [MARGIN] of an edge, where sampling blends.
         */
        fun patternAt(x: Double, y: Double): Int? {
            val edges = listOf(abs(x), abs(y), abs(x - FRAME_WIDTH), abs(y - FRAME_HEIGHT), abs(x - 80), abs(y - 10))
            if (edges.any { it < MARGIN }) return null
            if (x < 0 || y < 0 || x > FRAME_WIDTH || y > FRAME_HEIGHT) return CLEAR
            return colourAt(x, y)
        }

        /** The pattern's colour at buffer point ([x], [y]) within it. */
        fun colourAt(x: Double, y: Double): Int = when {
            y < 10 -> GREEN
            x < 80 -> RED
            else -> BLUE
        }

        /** A frame of [width] by [height], for queue tests. */
        fun frame(width: Int, height: Int) = PreviewFrame(
            Image.makeRaster(
                ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE),
                ByteArray(width * height * 4), width * 4))
    }
}
