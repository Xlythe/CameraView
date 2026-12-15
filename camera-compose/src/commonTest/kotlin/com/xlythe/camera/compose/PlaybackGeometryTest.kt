package com.xlythe.camera.compose

import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Where the viewer places media, and how it turns a picture upright. */
class PlaybackGeometryTest : PlatformTest() {
    @Test
    fun mediaIsPlacedAsComposesImagePlacesAPicture() {
        val video = IntSize(320, 240)
        val square = IntSize(400, 400)
        val ltr = LayoutDirection.Ltr
        assertEquals(IntRect(0, 50, 400, 350), placement(video, square, ContentScale.Fit, Alignment.Center, ltr))
        assertEquals(IntRect(-66, 0, 467, 400), placement(video, square, ContentScale.Crop, Alignment.Center, ltr))
        assertEquals(IntRect(0, 0, 400, 400), placement(video, square, ContentScale.FillBounds, Alignment.Center, ltr))
        assertEquals(IntRect(0, 0, 400, 300), placement(video, square, ContentScale.Fit, Alignment.TopStart, ltr))
        assertEquals(IntRect(0, 0, 320, 240), placement(video, square, ContentScale.Inside, Alignment.TopStart, ltr))
        assertEquals(
            IntRect(80, 0, 400, 240),
            placement(video, square, ContentScale.None, Alignment.TopStart, LayoutDirection.Rtl),
            "the start is on the right, right to left")
        assertNull(placement(IntSize.Zero, square, ContentScale.Fit, Alignment.Center, ltr))
        assertNull(placement(video, IntSize(0, 400), ContentScale.Fit, Alignment.Center, ltr))
    }

    @Test
    fun eachOrientationTurnsThenMirrorsTheStoredPixels() {
        // Six pixels of six colours, 3 wide and 2 high.
        val colors = listOf(Color.Red, Color.Green, Color.Blue, Color.Yellow, Color.Cyan, Color.Magenta)
        val stored = ImageBitmap(3, 2)
        val canvas = Canvas(stored)
        colors.forEachIndexed { i, color ->
            val x = (i % 3).toFloat()
            val y = (i / 3).toFloat()
            canvas.drawRect(Rect(x, y, x + 1, y + 1), Paint().apply { this.color = color })
        }
        for (orientation in MediaOrientation.entries) {
            val upright = stored.upright(orientation)
            val quarter = orientation.rotationDegrees % 180 != 0
            assertEquals(if (quarter) IntSize(2, 3) else IntSize(3, 2), IntSize(upright.width, upright.height), "$orientation")
            val pixels = IntArray(6)
            upright.readPixels(pixels)
            for (i in colors.indices) {
                val (x, y) = expectedPosition(i % 3, i / 3, 3, 2, orientation)
                assertEquals(
                    colors[i].toArgb(), pixels[y * upright.width + x],
                    "$orientation: the stored pixel at ${i % 3},${i / 3} belongs at $x,$y")
            }
        }
    }

    /**
     * Where the stored pixel at [x], [y] of a [width] x [height] picture lies once upright: turned
     * clockwise by the orientation's degrees, then mirrored left to right, worked out point by point.
     */
    private fun expectedPosition(x: Int, y: Int, width: Int, height: Int, orientation: MediaOrientation): Pair<Int, Int> {
        val (turnedX, turnedY, turnedWidth) = when (orientation.rotationDegrees) {
            90 -> Triple(height - 1 - y, x, height)
            180 -> Triple(width - 1 - x, height - 1 - y, width)
            270 -> Triple(y, width - 1 - x, height)
            else -> Triple(x, y, width)
        }
        return (if (orientation.isMirrored) turnedWidth - 1 - turnedX else turnedX) to turnedY
    }
}
