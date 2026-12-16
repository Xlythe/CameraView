package com.xlythe.camera.compose.desktop

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import com.xlythe.camera.compose.Affine
import com.xlythe.camera.compose.CameraOverlay
import com.xlythe.camera.compose.media.PreparedOverlay
import com.xlythe.camera.compose.overlayPlacement
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How the desktop draws an overlay over a BGRA frame on the CPU. */
class DesktopOverlayTest {
    @Test
    fun anOverlayCoversItsBoundsTheRightWayRoundAndNothingElse() {
        for (mirrored in listOf(false, true)) {
            val frame = greyFrame()
            draw(frame, CameraOverlay(halves(), Rect(0.25f, 0.2f, 0.75f, 0.6f)), mirrored)
            // Magenta on the left as it's shown, which a mirrored frame stores on the right.
            val (magentaX, yellowX) = if (mirrored) 55 to 35 else 35 to 55
            assertEquals(MAGENTA, frame.pixel(magentaX, 20), "mirrored $mirrored")
            assertEquals(YELLOW, frame.pixel(yellowX, 20), "mirrored $mirrored")
            for ((x, y) in listOf(10 to 20, 90 to 20, 50 to 5, 50 to 40)) {
                assertEquals(GREY, frame.pixel(x, y), "($x, $y) is outside it, mirrored $mirrored")
            }
        }
    }

    @Test
    fun aTranslucentOverlayMixesWithTheFrameUnderIt() {
        val frame = greyFrame()
        draw(frame, CameraOverlay(white(), Rect(0f, 0f, 1f, 1f), alpha = 0.5f), false)
        val (r, g, b) = frame.pixel(50, 25).let { Triple(it shr 16 and 0xFF, it shr 8 and 0xFF, it and 0xFF) }
        // Half of white over 128 is 191.5.
        for (channel in listOf(r, g, b)) assertTrue(abs(channel - 192) <= 1, "half white over grey, not $channel")
    }

    @Test
    fun anOverlayLandsOnThePartOfTheFrameTheViewfinderShows() {
        val frame = greyFrame()
        // The viewfinder shows the middle half across, so an overlay over all it shows covers that.
        val overlay = CameraOverlay(white(), Rect(0f, 0f, 1f, 1f))
        PreparedOverlay(overlay).draw(
            frame, STRIDE, WIDTH, HEIGHT,
            overlayPlacement(overlay.bounds, Rect(0.25f, 0f, 0.75f, 1f), 0, false).then(PIXELS))
        assertEquals(WHITE, frame.pixel(30, 25))
        assertEquals(WHITE, frame.pixel(70, 25))
        assertEquals(GREY, frame.pixel(20, 25))
        assertEquals(GREY, frame.pixel(80, 25))
    }

    /** Draws [overlay] over [frame], the whole of which the viewfinder shows, mirrored where [mirrored] says. */
    private fun draw(frame: ByteBuffer, overlay: CameraOverlay, mirrored: Boolean) {
        PreparedOverlay(overlay).draw(
            frame, STRIDE, WIDTH, HEIGHT, overlayPlacement(overlay.bounds, null, 0, mirrored).then(PIXELS))
    }

    private companion object {
        /** The frame's width. */
        const val WIDTH = 100

        /** The frame's height. */
        const val HEIGHT = 50

        /** Bytes from one of the frame's rows to the next, with padding past its pixels. */
        const val STRIDE = WIDTH * 4 + 16

        /** Grey, as 0xRRGGBB. */
        const val GREY = 0x808080

        /** Magenta. */
        const val MAGENTA = 0xFF00FF

        /** Yellow. */
        const val YELLOW = 0xFFFF00

        /** White. */
        const val WHITE = 0xFFFFFF

        /** Fractions of the frame to its pixels. */
        val PIXELS = Affine(WIDTH.toDouble(), 0.0, 0.0, HEIGHT.toDouble(), 0.0, 0.0)

        /** An opaque grey BGRA frame. */
        fun greyFrame(): ByteBuffer = ByteBuffer.allocate(STRIDE * HEIGHT).also { frame ->
            for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
                frame.put(y * STRIDE + x * 4, byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), -1))
            }
        }

        /** The pixel at ([x], [y]), as 0xRRGGBB. */
        fun ByteBuffer.pixel(x: Int, y: Int): Int {
            val at = y * STRIDE + x * 4
            return (get(at + 2).toInt() and 0xFF shl 16) or (get(at + 1).toInt() and 0xFF shl 8) or (get(at).toInt() and 0xFF)
        }

        /** A picture whose left half is magenta and right half yellow. */
        fun halves(): ImageBitmap = ImageBitmap(8, 4).also { image ->
            val canvas = Canvas(image)
            canvas.drawRect(0f, 0f, 4f, 4f, Paint().apply { color = Color.Magenta })
            canvas.drawRect(4f, 0f, 8f, 4f, Paint().apply { color = Color.Yellow })
        }

        /** A white picture. */
        fun white(): ImageBitmap = ImageBitmap(4, 4).also { image ->
            Canvas(image).drawRect(0f, 0f, 4f, 4f, Paint().apply { color = Color.White })
        }
    }
}
