package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.FRONT
import com.xlythe.camera.compose.photo.ArgbPicture
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CameraBackgroundTest {
    @Test
    fun aBackgroundIsEqualToAnotherOfTheSameThing() {
        assertEquals(CameraBackground.color(Color.Green), CameraBackground.color(Color.Green))
        assertNotEquals(CameraBackground.color(Color.Green), CameraBackground.color(Color.Red))
        val look = Look(ColorMatrix().apply { setToSaturation(0f) })
        assertEquals(CameraBackground.look(look), CameraBackground.look(look))
        val image = Pixelled(2, 2, IntArray(4))
        assertEquals(CameraBackground.image(image), CameraBackground.image(image))
        assertNotEquals(CameraBackground.image(image), CameraBackground.color(Color.Black))
        assertFailsWith<IllegalArgumentException> { CameraBackground.image(Pixelled(0, 4, IntArray(0))) }
    }

    @Test
    fun aColourIsDrawnOpaque() {
        assertEquals(0x00FF00, CameraBackground.color(Color.Green).rgb)
        assertEquals(0x00FF00, CameraBackground.color(Color.Green.copy(alpha = 0.2f)).rgb)
        assertNull(CameraBackground.look(Look()).rgb)
    }

    @Test
    fun aPictureCoversWhatsShownCentred() {
        // Wider than shown: as tall, and past both sides by the same amount.
        assertRect(Rect(-0.5f, 0f, 1.5f, 1f), backgroundBounds(200, 100, 100f, 100f))
        // Taller than shown: as wide, past the top and bottom alike.
        assertRect(Rect(0f, -0.5f, 1f, 1.5f), backgroundBounds(100, 200, 100f, 100f))
        // The shape shown, in pixels, decides, not the picture's size.
        assertRect(Rect(0f, 0f, 1f, 1f), backgroundBounds(40, 30, 1600f, 1200f))
        // A square on a portrait frame: as tall, so wider than shown.
        assertRect(Rect(-1f / 6f, 0f, 7f / 6f, 1f), backgroundBounds(1, 1, 300f, 400f))
    }

    @Test
    fun aPictureIsDrawnOpaqueOverBlack() {
        val pixels = CameraBackground.image(Pixelled(2, 1, intArrayOf(0x80FF8000.toInt(), 0xFF102030.toInt())))
            .opaquePixels()
        assertNotNull(pixels)
        assertEquals(0xFF804000.toInt(), pixels.argb[0], "half of each channel, opaque")
        assertEquals(0xFF102030.toInt(), pixels.argb[1])
        assertNull(CameraBackground.color(Color.Red).opaquePixels())
    }

    @Test
    fun theBackgroundGoesBehindThePersonByHowSureTheMatteIs() {
        val camera = floatArrayOf(1f, 0.5f, 0f)
        val background = floatArrayOf(0f, 1f, 0.2f)
        assertColor(camera, behindPerson(camera, background, 1f))
        assertColor(background, behindPerson(camera, background, 0f))
        assertColor(floatArrayOf(0.5f, 0.75f, 0.1f), behindPerson(camera, background, 0.5f))
        // A matte's overshoot is held to its range.
        assertColor(camera, behindPerson(camera, background, 1.4f))
        assertColor(background, behindPerson(camera, background, -0.2f))
    }

    @Test
    fun aMatteIsReadBetweenItsCellsAsATextureIs() {
        val matte = FrameMatte(0, 2, 1, floatArrayOf(1f, 0f))
        assertClose(1f, matte.at(0.1f, 0.5f), "held at its first cell before its middle")
        assertClose(1f, matte.at(0.25f, 0.5f), "the first cell's middle")
        assertClose(0.5f, matte.at(0.5f, 0.5f), "half way between the cells")
        assertClose(0f, matte.at(0.75f, 0.5f), "the second cell's middle")
        assertClose(0f, matte.at(1f, 0.5f), "held past its last")
        assertFailsWith<IllegalArgumentException> { FrameMatte(0, 2, 2, FloatArray(3)) }
    }

    @Test
    fun aMatteFoundUprightIsTurnedBackOntoTheFrame() {
        // A person in the upright picture's left column, of a frame turned 90 degrees to be
        // upright: its left column is the frame's bottom row.
        val found = FoundMatte(2, 2, floatArrayOf(1f, 0f, 1f, 0f))
        val matte = assertNotNull(FrameMatte.unturned(7, found, 90))
        assertEquals(7, matte.timestampNanos)
        assertClose(0f, matte.at(0.25f, 0.25f), "the frame's top row is the upright right column")
        assertClose(1f, matte.at(0.25f, 0.75f), "its bottom row is the upright left column")
        assertNull(FrameMatte.unturned(0, FoundMatte(0, 0, FloatArray(0)), 0))
    }

    @Test
    fun aStillsMatteIsFoundUprightAndLandsOnItAsStored() {
        // A picture stored on its side, turned 90 degrees clockwise to be seen: the segmenter
        // reads it upright, and finds the person at the upright top.
        val stored = ArgbPicture(4, 2, IntArray(8))
        val engine = object : MatteEngine {
            var read: Pair<Int, Int>? = null

            override fun segment(image: UprightImage): FoundMatte {
                read = image.width to image.height
                return FoundMatte(1, 2, floatArrayOf(1f, 0f))
            }

            override fun close() {}
        }
        val matte = assertNotNull(stillMatte(engine, stored, MediaOrientation.ROTATE_90))
        assertEquals(2 to 4, engine.read, "read upright")
        // The upright top is the stored picture's left.
        assertClose(1f, matte.at(0.1f, 0.5f), "the stored left")
        assertClose(0f, matte.at(0.9f, 0.5f), "the stored right")
    }

    @Test
    fun aFrameIsCopiedSmallForTheSegmenter() {
        // A 4x2 BGRA frame with a padded row, red on the left and blue on the right.
        val stride = 4 * 4 + 8
        val bytes = ByteArray(stride * 2)
        for (y in 0 until 2) for (x in 0 until 4) {
            val at = y * stride + x * 4
            if (x < 2) bytes[at + 2] = 0xFF.toByte() else bytes[at] = 0xFF.toByte()
            bytes[at + 3] = 0xFF.toByte()
        }
        val small = smallArgbOfBgra(4, 2, stride, 2) { bytes[it] }
        assertEquals(2, small.width)
        assertEquals(1, small.height)
        assertEquals(0xFFFF0000.toInt(), small.pixels[0])
        assertEquals(0xFF0000FF.toInt(), small.pixels[1])
        val whole = smallArgbOfBgra(4, 2, stride, 640) { bytes[it] }
        assertEquals(4 to 2, whole.width to whole.height, "never made larger")
    }

    @Test
    fun theMattesTakeAFrameAtATimeAndCloseTheSegmenter() = runTest {
        val engine = CountingEngine()
        var made = 0
        val mattes = FrameMattes({ made++; engine }, UnconfinedTestDispatcher(testScheduler))
        assertNull(mattes.latest, "no matte before a frame")
        assertTrue(mattes.wantsFrame)

        mattes.offer(ArgbPicture(2, 2, IntArray(4)), 90, 11, 4, 2)
        val first = assertNotNull(mattes.latest)
        assertEquals(11, first.timestampNanos)
        assertEquals(1, engine.reads)
        mattes.offer(ArgbPicture(2, 2, IntArray(4)), 90, 12, 4, 2)
        assertEquals(12, mattes.latest?.timestampNanos)
        assertEquals(1, made, "one segmenter for every frame")
        assertEquals(12, mattes.latestFor(4, 2)?.timestampNanos, "for frames of its size")
        assertNull(mattes.latestFor(2, 4), "not for frames turned another way")

        // A frame the segmenter fails on keeps the matte before it.
        engine.fails = true
        mattes.offer(ArgbPicture(2, 2, IntArray(4)), 90, 13, 4, 2)
        assertEquals(12, mattes.latest?.timestampNanos)
        assertTrue(mattes.wantsFrame, "free again after a failure")

        mattes.close()
        runCurrent()
        assertTrue(engine.closed, "the segmenter is closed with them")
        mattes.offer(ArgbPicture(2, 2, IntArray(4)), 90, 14, 4, 2)
        assertEquals(12, mattes.latest?.timestampNanos, "no frame is taken once closed")
    }

    @Test
    fun theSessionHandsThePlatformItsBackgroundAndKeepsItAcrossCameras() = runTest {
        val provider = FakeCameraProvider()
        val session = CameraSession(provider, backgroundScope).also { runCurrent() }
        val background = CameraBackground.color(Color.Green)

        session.setBackground(background)
        runCurrent()
        assertEquals(listOf<CameraBackground?>(background), provider.backgrounds)
        assertEquals(background, session.background.value)

        openNow(session, provider, BACK)
        openNow(session, provider, FRONT)
        session.close()
        runCurrent()
        assertEquals(listOf<CameraBackground?>(background), provider.backgrounds, "set once, for every camera")

        session.setBackground(null)
        runCurrent()
        assertEquals(listOf(background, null), provider.backgrounds)
        assertNull(session.background.value)
    }

    /** Opens [camera] and lets the fake open it. */
    private fun TestScope.openNow(session: CameraSession, provider: FakeCameraProvider, camera: CameraInfo) {
        val result = async { session.open(camera.id) }
        runCurrent()
        provider.opens.last().succeed()
        runCurrent()
        assertIs<CameraSessionState.Open>(result.getCompleted())
    }

    private fun assertClose(expected: Float, actual: Float, what: String) {
        assertTrue(abs(expected - actual) < 1e-4f, "$what: $expected != $actual")
    }

    private fun assertColor(expected: FloatArray, actual: FloatArray) {
        for (i in 0 until 3) assertClose(expected[i], actual[i], "channel $i")
    }

    private fun assertRect(expected: Rect, actual: Rect) {
        assertClose(expected.left, actual.left, "left of $actual")
        assertClose(expected.top, actual.top, "top of $actual")
        assertClose(expected.right, actual.right, "right of $actual")
        assertClose(expected.bottom, actual.bottom, "bottom of $actual")
    }

    /** A segmenter that finds a person on the left of every picture, counting its reads. */
    private class CountingEngine : MatteEngine {
        /** How many pictures it has read. */
        var reads = 0

        /** Whether its next reads fail. */
        var fails = false

        /** Whether it's been closed. */
        var closed = false

        override fun segment(image: UprightImage): FoundMatte {
            if (fails) throw IllegalStateException("A segmenter's failure")
            reads++
            return FoundMatte(2, 1, floatArrayOf(1f, 0f))
        }

        override fun close() {
            closed = true
        }
    }

    /** A picture whose pixels are [argb], row by row. */
    private class Pixelled(
        override val width: Int,
        override val height: Int,
        /** Its pixels. */
        private val argb: IntArray,
    ) : ImageBitmap {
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
        ) {
            for (y in 0 until height) for (x in 0 until width) {
                buffer[bufferOffset + y * stride + x] = argb[(startY + y) * this.width + startX + x]
            }
        }

        override fun prepareToDraw() = Unit
    }
}
