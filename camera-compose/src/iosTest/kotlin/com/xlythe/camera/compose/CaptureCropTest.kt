package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
}
