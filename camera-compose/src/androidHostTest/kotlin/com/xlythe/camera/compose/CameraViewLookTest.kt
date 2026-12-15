package com.xlythe.camera.compose

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.ColorMatrix
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.random.Random
import kotlin.test.assertEquals

/**
 * A shared look means on Android what it means everywhere: camera-view's own look, made from it,
 * grades every colour to the very level the shared table does, which is what the desktop draws
 * and the other platforms are held to.
 */
@RunWith(AndroidJUnit4::class)
@Config(minSdk = 21)
class CameraViewLookTest {
    @Test
    fun camerasViewsLookGradesEachColourAsTheSharedTableDoes() {
        val warm = ColorMatrix(floatArrayOf(
            1.1f, 0.05f, 0f, 9f, 12f,
            0f, 1f, 0.05f, 9f, 4f,
            0.05f, 0f, 0.85f, 9f, -10f,
            0f, 0f, 0f, 1f, 0f,
        ))
        val grey = ColorMatrix().apply { setToSaturation(0f) }
        val film = ColorLut.parseCube(FILM_CUBE)
        val shaped = ColorLut.parseCube("LUT_1D_SIZE 3\nLUT_3D_SIZE 2\nLUT_3D_INPUT_RANGE 0 1.5\n" +
            "0 0 0\n0.9 0.7 0.5\n1.5 1.5 1.5\n" + SWAPPED_SAMPLES)
        val looks = listOf(
            Look(warm),
            Look(grey, intensity = 0.4f),
            Look(lut = film),
            Look(warm, film, intensity = 0.7f),
            Look(lut = shaped),
        )
        for (look in looks) {
            val pixels = COLOURS.copyOf()
            val bitmap = Bitmap.createBitmap(pixels, SIDE, SIDE, Bitmap.Config.ARGB_8888)
                .copy(Bitmap.Config.ARGB_8888, true)
            cameraViewLook(look, look.lut?.let(::cameraViewLut)).apply(bitmap)
            bitmap.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)

            val table = LookTable.of(look)!!
            val out = FloatArray(3)
            var differences = 0
            for (i in COLOURS.indices) {
                val colour = COLOURS[i]
                table.apply(Color.red(colour) / 255f, Color.green(colour) / 255f, Color.blue(colour) / 255f, out)
                val expected = Color.rgb(level(out[0]), level(out[1]), level(out[2]))
                if (expected != pixels[i]) differences++
            }
            assertEquals(0, differences, "colours graded differently by $look")
        }
    }

    @Test
    fun aComposeMatrixBecomesCameraViewsWithItsOffsetsOnTheZeroToOneScale() {
        val matrix = floatArrayOf(
            1f, 2f, 3f, 4f, 51f,
            5f, 6f, 7f, 8f, 102f,
            9f, 10f, 11f, 12f, 255f,
            13f, 14f, 15f, 16f, 17f,
        )
        assertEquals(
            listOf(1f, 5f, 9f, 0f, 2f, 6f, 10f, 0f, 3f, 7f, 11f, 0f, 0.2f, 0.4f, 1f, 1f),
            cameraViewMatrix(matrix).toList())
    }

    private companion object {
        /** The bitmap's side. */
        const val SIDE = 64

        /** Colours over the whole cube: its corners, its edges, and a spread at random. */
        val COLOURS = IntArray(SIDE * SIDE) { i ->
            val corner = i % 8
            if (i < 8) {
                Color.rgb(255 * (corner and 1), 255 * (corner shr 1 and 1), 255 * (corner shr 2 and 1))
            } else {
                val random = Random(i)
                Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256))
            }
        }

        /** A 2x2x2 table's samples that swap red and blue. */
        val SWAPPED_SAMPLES = buildString {
            for (b in 0..1) for (g in 0..1) for (r in 0..1) append("$b $g $r\n")
        }

        /** A 5x5x5 table that's far from linear: lifted shadows, a warm cast and a crush. */
        val FILM_CUBE = buildString {
            append("TITLE \"Film\"\nLUT_3D_SIZE 5\n")
            for (b in 0..4) for (g in 0..4) for (r in 0..4) {
                fun curve(x: Float) = 0.06f + 0.9f * x * x * (3 - 2 * x)
                append("${curve(r / 4f) * 1.05f} ${curve(g / 4f)} ${curve(b / 4f) * 0.9f}\n")
            }
        }

        /** A channel from 0 to 1 as camera-view rounds it. */
        fun level(value: Float): Int = Math.round(value * 255)
    }
}
