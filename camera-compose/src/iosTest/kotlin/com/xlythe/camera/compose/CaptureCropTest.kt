package com.xlythe.camera.compose

import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CaptureCropTest {
    @Test
    fun aCropGrowsOutToWholePixelsAndToEvenOnesForVideo() {
        val frame = Rect(0.1f, 0.1f, 0.55f, 0.9f)
        assertEquals(PixelRect(64, 48, 288, 384), pixelRect(frame, 640, 480, even = true))
        assertEquals(PixelRect(64, 48, 288, 384), pixelRect(frame, 640, 480, even = false))
        assertEquals(PixelRect(33, 0, 34, 10), pixelRect(Rect(0.33f, 0f, 0.67f, 0.5f), 100, 20, even = false))
        assertEquals(PixelRect(32, 0, 36, 10), pixelRect(Rect(0.33f, 0f, 0.67f, 0.5f), 100, 20, even = true))
    }

    @Test
    fun theWholeFrameOrNothingOfItIsNoCrop() {
        assertNull(pixelRect(Rect(0f, 0f, 1f, 1f), 640, 480, even = true))
        assertNull(pixelRect(Rect(-0.1f, -0.1f, 1.1f, 1.1f), 640, 480, even = false))
        assertNull(pixelRect(Rect(0f, 0f, 1f, 1f), 641, 481, even = true), "an odd edge can't be kept")
        assertNull(pixelRect(Rect(0.5f, 0.5f, 0.5f, 0.9f), 640, 480, even = false))
    }

    @Test
    fun aRegionOfTheSensorsFrameLandsWhereThePreviewShowsIt() {
        val frame = Rect(0.1f, 0.2f, 0.4f, 0.7f)
        for (rotation in listOf(0, 90, 180, 270)) {
            for (mirrored in listOf(false, true)) {
                val geometry = PreviewGeometry(Resolution(640, 480), rotation, mirrored)
                val upright = if (rotation % 180 == 0) Size(640f, 480f) else Size(480f, 640f)
                val transform = previewTransform(
                    geometry, upright, ContentScale.FillBounds, Alignment.Center, LayoutDirection.Ltr)!!
                val view = transform.frameToView(frame)
                val expected = Rect(
                    view.left / upright.width, view.top / upright.height,
                    view.right / upright.width, view.bottom / upright.height)

                val actual = uprightRect(frame, rotation, mirrored)

                listOf(
                    expected.left to actual.left, expected.top to actual.top,
                    expected.right to actual.right, expected.bottom to actual.bottom,
                ).forEach { (want, got) ->
                    assertTrue(abs(want - got) < 1e-4f, "$rotation° mirrored $mirrored: $expected, not $actual")
                }
            }
        }
    }
}
