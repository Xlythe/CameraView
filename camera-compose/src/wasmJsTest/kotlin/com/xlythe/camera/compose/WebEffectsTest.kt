package com.xlythe.camera.compose

import androidx.compose.ui.graphics.ColorMatrix
import com.xlythe.camera.compose.web.BytesJs
import com.xlythe.camera.compose.web.EffectsJs
import com.xlythe.camera.compose.web.effectsBehind
import com.xlythe.camera.compose.web.effectsDraw
import com.xlythe.camera.compose.web.effectsMatte
import com.xlythe.camera.compose.web.effectsPixels
import com.xlythe.camera.compose.web.effectsTable
import com.xlythe.camera.compose.web.newEffects
import com.xlythe.camera.compose.web.releaseEffects
import com.xlythe.camera.compose.web.toByteArray
import com.xlythe.camera.compose.web.toBytesJs
import com.xlythe.camera.compose.web.toFloatBytes
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The browser's effects renderer against the shared references, pixel by pixel: a look as
 * [LookTable] grades each colour, and a background as [behindPerson] mixes each pixel by the
 * matte [FrameMatte.at] reads, on a picture of many colours drawn with no camera.
 */
class WebEffectsTest {
    /** Every pixel is graded as the shared table grades its colour, to within a level. */
    @Test
    fun aLookGradesEachPixelAsTheTableDoes() {
        val table = assertNotNull(LookTable.of(Look(LOOK, intensity = 0.8f)))
        val drawn = draw { effects -> effectsTable(effects, false, table.values.toFloatBytes()) }
        val off = worstLevel(drawn) { x, y, out ->
            val (r, g, b) = colourAt(x, y)
            table.apply(r / 255f, g / 255f, b / 255f, out)
            out
        }
        println("web-effects look worstOff=$off")
        assertTrue(off <= 1, "every pixel within a level of the table's, not $off")
    }

    /**
     * A colour behind the person is mixed with each pixel by how sure the matte is there, read
     * between its cells, as every platform mixes one.
     */
    @Test
    fun aBackgroundMixesEachPixelByTheMatte() {
        val matte = FrameMatte(0, 4, 3, floatArrayOf(0f, 0.25f, 1f, 0.5f, 1f, 0f, 0.75f, 0.1f, 0.3f, 0.9f, 0f, 1f))
        val drawn = draw { effects ->
            effectsBehind(effects, 1, BEHIND[0].toDouble(), BEHIND[1].toDouble(), BEHIND[2].toDouble())
            effectsMatte(effects, matte.values.toFloatBytes(), matte.width, matte.height)
        }
        val off = worstLevel(drawn) { x, y, _ ->
            val (r, g, b) = colourAt(x, y)
            behindPerson(
                floatArrayOf(r / 255f, g / 255f, b / 255f), BEHIND,
                matte.at((x + 0.5f) / SIZE, (y + 0.5f) / SIZE))
        }
        println("web-effects background worstOff=$off")
        assertTrue(off <= 1, "every pixel within a level of the reference's, not $off")
    }

    /** Draws the test picture with the effects [setUp] sets, and returns the RGBA pixels. */
    private fun draw(setUp: (EffectsJs) -> Unit): ByteArray {
        val effects = assertNotNull(newEffects(), "WebGL 2 in this browser")
        try {
            val source = ByteArray(SIZE * SIZE * 4)
            for (y in 0 until SIZE) {
                for (x in 0 until SIZE) {
                    val (r, g, b) = colourAt(x, y)
                    val at = (y * SIZE + x) * 4
                    source[at] = r.toByte()
                    source[at + 1] = g.toByte()
                    source[at + 2] = b.toByte()
                    source[at + 3] = -1
                }
            }
            setUp(effects)
            effectsDraw(effects, canvasOf(source.toBytesJs(), SIZE, SIZE), SIZE, SIZE)
            return effectsPixels(effects, SIZE, SIZE).toByteArray()
        } finally {
            releaseEffects(effects)
        }
    }

    private companion object {
        /** The test picture's side. */
        const val SIZE = 64

        /** A look that mixes the channels and moves them, as a grade might. */
        val LOOK = ColorMatrix(floatArrayOf(
            0.9f, 0.3f, 0.1f, 0f, 10f,
            0.1f, 0.7f, 0.2f, 0f, -20f,
            0.2f, 0.1f, 0.6f, 0f, 30f,
            0f, 0f, 0f, 1f, 0f,
        ))

        /** The colour behind the person, red, green and blue from 0 to 1. */
        val BEHIND = floatArrayOf(0.1f, 0.8f, 0.3f)

        /** The test picture's colour at ([x], [y]): every level of red and green, and blue across both. */
        fun colourAt(x: Int, y: Int): Triple<Int, Int, Int> =
            Triple(x * 255 / (SIZE - 1), y * 255 / (SIZE - 1), (x + y) * 255 / (2 * (SIZE - 1)))

        /** The worst level any channel of [drawn] is off what [expected] says, red to blue. */
        fun worstLevel(drawn: ByteArray, expected: (Int, Int, FloatArray) -> FloatArray): Int {
            val out = FloatArray(3)
            var worst = 0
            for (y in 0 until SIZE) {
                for (x in 0 until SIZE) {
                    val want = expected(x, y, out)
                    for (channel in 0 until 3) {
                        val got = drawn[(y * SIZE + x) * 4 + channel].toInt() and 0xFF
                        worst = maxOf(worst, abs(got - (want[channel].coerceIn(0f, 1f) * 255).roundToInt()))
                    }
                }
            }
            return worst
        }
    }
}

/** A canvas [width] x [height] with [rgba]'s pixels, rows from the top. */
private fun canvasOf(rgba: BytesJs, width: Int, height: Int): JsAny = js("""
    (function () {
        var canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        var context = canvas.getContext('2d');
        var image = context.createImageData(width, height);
        image.data.set(rgba);
        context.putImageData(image, 0, 0);
        return canvas;
    })()
""")
