package com.xlythe.camera.compose.media

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import com.xlythe.camera.compose.CameraBackground
import com.xlythe.camera.compose.FrameMatte
import com.xlythe.camera.compose.Look
import com.xlythe.camera.compose.LookTable
import com.xlythe.camera.compose.behindPerson
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The desktop's background renderer, a CPU one, held to the shared reference: every pixel
 * [behindPerson] of the camera's and the background's by the matte, on frames whose rows are
 * padded, drawn in place and not, at sizes that change from frame to frame and from many threads
 * at once, as several cameras' streams draw one background.
 */
class FrameBackgroundTest {
    @Test
    fun aColourIsDrawnBehindThePersonAsTheReferenceDrawsIt() {
        val background = PreparedBackground(CameraBackground.color(Color(0.2f, 0.8f, 0.4f)))
        for (inPlace in listOf(false, true)) {
            val frame = Frame(9, 5, padding = 12)
            val target = if (inPlace) frame.bytes else ByteBuffer.allocateDirect(frame.bytes.capacity())
            background.draw(frame.bytes, target, frame.stride, frame.width, frame.height, MATTE, null, false)
            frame.assertDrawn(target, "in place: $inPlace") { _, _ -> floatArrayOf(0.2f, 0.8f, 0.4f) }
        }
    }

    @Test
    fun withoutAMatteTheFrameIsLeftAsItIs() {
        val background = PreparedBackground(CameraBackground.color(Color.Green))
        val frame = Frame(6, 4, padding = 4)
        val target = ByteBuffer.allocateDirect(frame.bytes.capacity())
        background.draw(frame.bytes, target, frame.stride, frame.width, frame.height, null, null, false)
        for (y in 0 until frame.height) for (x in 0 until frame.width) {
            assertEquals(frame.camera(x, y).toList(), frame.read(target, x, y).toList(), "($x, $y)")
        }
    }

    @Test
    fun aLookBackgroundIsTheCamerasOwnFrameThroughIt() {
        val grey = Look(ColorMatrix().apply { setToSaturation(0f) })
        val table = LookTable.of(grey)!!
        val background = PreparedBackground(CameraBackground.look(grey))
        val frame = Frame(8, 3, padding = 0)
        val target = ByteBuffer.allocateDirect(frame.bytes.capacity())
        background.draw(frame.bytes, target, frame.stride, frame.width, frame.height, MATTE, null, false)
        frame.assertDrawn(target, "a grey look") { x, y -> table.through(frame.camera(x, y)) }
    }

    @Test
    fun aPictureLandsAsTheViewfinderShowsItWhateverTheFrameSize() {
        val background = PreparedBackground(CameraBackground.image(halves()))
        // Sizes that change between frames, and back, each with the picture where it lands.
        for ((width, height) in listOf(16 to 8, 12 to 12, 16 to 8, 10 to 20)) {
            val frame = Frame(width, height, padding = 8)
            val target = ByteBuffer.allocateDirect(frame.bytes.capacity())
            background.draw(frame.bytes, target, frame.stride, width, height, NO_ONE, null, false)
            // Magenta on the left and yellow on the right, the same way round, whatever the shape.
            assertEquals(listOf(1f, 0f, 1f), frame.read(target, 0, height / 2).toList(), "${width}x$height left")
            assertEquals(listOf(1f, 1f, 0f), frame.read(target, width - 1, height / 2).toList(), "${width}x$height right")
        }
        // A mirrored preview mirrors the frame, so the picture is drawn mirrored on it to be seen
        // the right way round.
        val frame = Frame(16, 8, padding = 0)
        val target = ByteBuffer.allocateDirect(frame.bytes.capacity())
        background.draw(frame.bytes, target, frame.stride, 16, 8, NO_ONE, null, true)
        assertEquals(listOf(1f, 1f, 0f), frame.read(target, 0, 4).toList(), "mirrored, yellow is stored on the left")
        // Only the part the viewfinder shows is covered: its left edge is the shown part's.
        val shown = Rect(0.25f, 0f, 0.75f, 1f)
        background.draw(frame.bytes, target, frame.stride, 16, 8, NO_ONE, shown, false)
        assertEquals(listOf(1f, 0f, 1f), frame.read(target, 4, 4).toList(), "the shown left edge is magenta")
        assertEquals(listOf(1f, 1f, 0f), frame.read(target, 11, 4).toList(), "the shown right edge is yellow")
    }

    @Test
    fun oneBackgroundDrawsOnManyStreamsAtOnce() {
        val background = PreparedBackground(CameraBackground.image(halves()))
        val pool = Executors.newFixedThreadPool(4)
        try {
            val draws = (0 until 64).map { i ->
                pool.submit {
                    val width = if (i % 2 == 0) 16 else 24
                    val frame = Frame(width, 8, padding = 4)
                    val target = ByteBuffer.allocateDirect(frame.bytes.capacity())
                    background.draw(frame.bytes, target, frame.stride, width, 8, NO_ONE, null, false)
                    check(frame.read(target, 0, 4).toList() == listOf(1f, 0f, 1f)) { "draw $i at $width" }
                    check(frame.read(target, width - 1, 4).toList() == listOf(1f, 1f, 0f)) { "draw $i at $width" }
                }
            }
            draws.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    /** A [width] x [height] BGRA frame of a made-up scene, each row [padding] bytes longer than its pixels. */
    private class Frame(val width: Int, val height: Int, padding: Int) {
        /** Bytes from one row to the next. */
        val stride = width * 4 + padding

        /** The frame. */
        val bytes: ByteBuffer = ByteBuffer.allocateDirect(stride * height).also { bytes ->
            for (y in 0 until height) for (x in 0 until width) {
                val c = camera(x, y)
                val at = y * stride + x * 4
                bytes.put(at, level(c[2]))
                bytes.put(at + 1, level(c[1]))
                bytes.put(at + 2, level(c[0]))
                bytes.put(at + 3, 0xFF.toByte())
            }
        }

        /** The scene's colour at ([x], [y]). */
        fun camera(x: Int, y: Int): FloatArray =
            floatArrayOf((x * 23 % 256) / 255f, (y * 61 % 256) / 255f, ((x + y) * 37 % 256) / 255f)

        /** The colour drawn at ([x], [y]) in [target]. */
        fun read(target: ByteBuffer, x: Int, y: Int): FloatArray {
            val at = y * stride + x * 4
            return floatArrayOf(
                (target.get(at + 2).toInt() and 0xFF) / 255f,
                (target.get(at + 1).toInt() and 0xFF) / 255f,
                (target.get(at).toInt() and 0xFF) / 255f)
        }

        /** Checks each pixel of [target] is within [TOLERANCE] of the reference over [behind]. */
        fun assertDrawn(target: ByteBuffer, what: String, behind: (Int, Int) -> FloatArray) {
            for (y in 0 until height) for (x in 0 until width) {
                val expected = behindPerson(camera(x, y), behind(x, y), MATTE.at((x + 0.5f) / width, (y + 0.5f) / height))
                val drawn = read(target, x, y)
                for (i in 0 until 3) {
                    assertTrue(abs(expected[i] - drawn[i]) * 255 <= TOLERANCE, "$what at ($x, $y): ${expected.toList()} != ${drawn.toList()}")
                }
            }
        }

        private fun level(value: Float): Byte = (value * 255).roundToInt().toByte()
    }

    private companion object {
        /** How far a pixel may be from the reference, in levels: the rounding of two 8-bit steps. */
        const val TOLERANCE = 2.01f

        /** A person on the left, sure, and none on the right, with a soft edge between. */
        val MATTE = FrameMatte(0, 4, 2, floatArrayOf(1f, 1f, 0.5f, 0f, 1f, 0.7f, 0f, 0f))

        /** No one anywhere. */
        val NO_ONE = FrameMatte(0, 1, 1, floatArrayOf(0f))

        /** A picture whose left half is magenta and right half yellow. */
        fun halves(): ImageBitmap = ImageBitmap(64, 32).also { image ->
            val canvas = Canvas(image)
            canvas.drawRect(0f, 0f, 32f, 32f, Paint().apply { color = Color.Magenta })
            canvas.drawRect(32f, 0f, 64f, 32f, Paint().apply { color = Color.Yellow })
        }

        /** [rgb] through the table, between its samples. */
        fun LookTable.through(rgb: FloatArray): FloatArray = FloatArray(3).also { apply(rgb[0], rgb[1], rgb[2], it) }
    }
}
