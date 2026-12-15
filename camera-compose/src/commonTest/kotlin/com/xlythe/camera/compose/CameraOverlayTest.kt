package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.FRONT
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CameraOverlayTest {
    @Test
    fun anOverlayChecksWhatItIsGiven() {
        val image = ImageStub(4, 2)
        assertFailsWith<IllegalArgumentException> { CameraOverlay(image, Rect(0.5f, 0.5f, 0.5f, 1f)) }
        assertFailsWith<IllegalArgumentException> { CameraOverlay(image, Rect(0f, 0f, Float.NaN, 1f)) }
        assertFailsWith<IllegalArgumentException> { CameraOverlay(image, alpha = 1.5f) }
        assertEquals(CameraOverlay(image, Rect(0f, 0f, 0.5f, 0.5f)), CameraOverlay(image, Rect(0f, 0f, 0.5f, 0.5f)))
        assertTrue(CameraOverlay(image) != CameraOverlay(ImageStub(4, 2)), "a different picture is a different overlay")
    }

    @Test
    fun anOverlayLandsOnTheFrameWhereTheViewfinderShowsIt() {
        val visible = Rect(0.1f, 0.2f, 0.9f, 0.7f)
        val bounds = Rect(0.05f, 0.6f, 0.45f, 0.95f)
        val random = Random(624)
        for (turn in listOf(0, 90, 180, 270)) for (mirrored in listOf(false, true)) {
            val placement = overlayPlacement(bounds, visible, turn, mirrored)
            repeat(20) {
                val u = random.nextDouble()
                val v = random.nextDouble()
                val frameX = placement.mapX(u, v)
                val frameY = placement.mapY(u, v)
                // The frame point as the viewfinder shows it: the shown part, turned, mirrored.
                val inX = (frameX - visible.left) / visible.width
                val inY = (frameY - visible.top) / visible.height
                val (turnedX, turnedY) = when (turn) {
                    90 -> 1 - inY to inX
                    180 -> 1 - inX to 1 - inY
                    270 -> inY to 1 - inX
                    else -> inX to inY
                }
                val shownX = if (mirrored) 1 - turnedX else turnedX
                assertClose(bounds.left + u * bounds.width, shownX, "x, turned $turn, mirrored $mirrored")
                assertClose(bounds.top + v * bounds.height, turnedY, "y, turned $turn, mirrored $mirrored")
            }
        }
    }

    @Test
    fun anOverlayOnAFrameShownWholeAndUprightIsItsBounds() {
        val placement = overlayPlacement(Rect(0.25f, 0.5f, 0.75f, 1f), null, 0, false)
        assertClose(0.25, placement.mapX(0.0, 0.0), "left")
        assertClose(0.5, placement.mapY(0.0, 0.0), "top")
        assertClose(0.75, placement.mapX(1.0, 1.0), "right")
        assertClose(1.0, placement.mapY(1.0, 1.0), "bottom")
    }

    @Test
    fun anOverlaysPixelsPremultiplyIntoBgra() {
        val pixels = OverlayPixels(3, 1, intArrayOf(0xFF336699.toInt(), 0x80FF0000.toInt(), 0x00FFFFFF))
        assertContentEquals(
            byteArrayOf(
                0x99.toByte(), 0x66, 0x33, 0xFF.toByte(),
                0, 0, 0x80.toByte(), 0x80.toByte(),
                0, 0, 0, 0,
            ),
            pixels.premultipliedBgra())
    }

    @Test
    fun theSessionHandsThePlatformEachListAndKeepsItAcrossCameras() = runTest {
        val provider = FakeCameraProvider()
        val session = CameraSession(provider, backgroundScope).also { runCurrent() }
        val overlay = CameraOverlay(ImageStub(4, 2), Rect(0f, 0f, 0.5f, 0.5f), alpha = 0.5f)
        val set = mutableListOf(overlay)

        session.setOverlays(set)
        set.clear()
        runCurrent()
        assertEquals(listOf(listOf(overlay)), provider.overlays, "the list as it was set")
        assertEquals(listOf(overlay), session.overlays.value)

        openNow(session, provider, BACK)
        openNow(session, provider, FRONT)
        session.close()
        runCurrent()
        assertEquals(listOf(listOf(overlay)), provider.overlays, "set once, for every camera")

        session.setOverlays(emptyList())
        runCurrent()
        assertEquals(listOf(listOf(overlay), emptyList()), provider.overlays)
        assertEquals(emptyList(), session.overlays.value)
    }

    /** Opens [camera] and lets the fake open it. */
    private fun TestScope.openNow(session: CameraSession, provider: FakeCameraProvider, camera: CameraInfo) {
        val result = async { session.open(camera.id) }
        runCurrent()
        provider.opens.last().succeed()
        runCurrent()
        assertIs<CameraSessionState.Open>(result.getCompleted())
    }

    private fun assertClose(expected: Double, actual: Double, what: String) {
        assertTrue(abs(expected - actual) < 1e-9, "$what: $expected != $actual")
    }

    private fun assertClose(expected: Float, actual: Double, what: String) =
        assertClose(expected.toDouble(), actual, what)
}

/** A picture of [width] by [height] that has no pixels, for what doesn't read them. */
internal class ImageStub(override val width: Int, override val height: Int) : ImageBitmap {
    override val colorSpace = ColorSpaces.Srgb
    override val hasAlpha = true
    override val config = ImageBitmapConfig.Argb8888

    override fun readPixels(
        buffer: IntArray,
        startX: Int,
        startY: Int,
        width: Int,
        height: Int,
        bufferOffset: Int,
        stride: Int,
    ) = Unit

    override fun prepareToDraw() = Unit
}
