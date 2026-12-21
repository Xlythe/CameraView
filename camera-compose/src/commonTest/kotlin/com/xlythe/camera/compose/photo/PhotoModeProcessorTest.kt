package com.xlythe.camera.compose.photo

import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.PhotoMode
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The library's own photo modes, as every platform but Android's own processing runs them. */
class PhotoModeProcessorTest {
    private val processor = PhotoModeProcessor(null, null)

    @Test
    fun nightBrightensADarkBurstAndAveragesItsNoiseAway() = runTest {
        // Dark, with detail that changes from each pixel to the next, as a scene's does, so a
        // frame a pixel out shows through the noise.
        val clean = picture(160, 120) { x, y ->
            (37 + 30 * sin(0.8 * x + 0.35 * y) * cos(0.55 * y - 0.25 * x)).roundToInt()
        }
        val noisy = (0 until PhotoModeProcessor.NIGHT_FRAMES).map { noisy(clean, 8, seed = 10 + it) }

        val merged = processor.merge(noisy, PhotoMode.NIGHT, MediaOrientation.NORMAL)!!
        val one = processor.merge(noisy.take(1), PhotoMode.NIGHT, MediaOrientation.NORMAL)!!
        val ideal = processor.merge(List(6) { clean }, PhotoMode.NIGHT, MediaOrientation.NORMAL)!!

        assertEquals(PhotoMode.NIGHT, merged.look)
        assertTrue(meanOf(merged.picture) > 1.5 * meanOf(clean), "Night brightens the scene")
        val averaged = rms(merged.picture, ideal.picture)
        val single = rms(one.picture, ideal.picture)
        assertTrue(averaged < 0.6 * single, "Six frames keep $averaged of one frame's $single noise")
    }

    @Test
    fun framesThatMovedAreLinedUpBeforeTheyAreAveraged() = runTest {
        val scene = textured(200, 160, low = 60, high = 190, seed = 2)
        val moves = listOf(0 to 0, 3 to 2, -2 to 1, 1 to -3)
        val frames = moves.map { (dx, dy) -> shifted(scene, dx, dy) }

        val merged = processor.merge(frames, PhotoMode.AUTO, MediaOrientation.NORMAL)!!
        val reference = frames[merged.reference]

        assertNull(merged.look, "A mid-grey scene takes neither night nor HDR")
        // Inside the margin every frame covers, the average of lined-up frames is the reference.
        var difference = 0L
        var count = 0
        for (y in 8 until 152) {
            for (x in 8 until 192) {
                difference += abs(grey(merged.picture.pixels[y * 200 + x]) - grey(reference.pixels[y * 200 + x]))
                count++
            }
        }
        assertTrue(difference / count.toDouble() < 2.0, "Lined up within ${difference / count.toDouble()}")
    }

    @Test
    fun hdrLiftsTheShadowsOfAContrastySceneAndKeepsItsHighlights() = runTest {
        val scene = picture(200, 120) { x, y ->
            val texture = ((x / 4 + y / 4) % 2) * 6
            if (x < 100) 6 + texture else 235 + texture / 2
        }
        val merged = processor.merge(List(PhotoModeProcessor.HDR_FRAMES) { scene }, PhotoMode.HDR, MediaOrientation.NORMAL)!!

        val shadowsBefore = meanOf(scene, 0 until 90)
        val shadowsAfter = meanOf(merged.picture, 0 until 90)
        assertTrue(shadowsAfter > shadowsBefore + 10, "Shadows from $shadowsBefore to $shadowsAfter")
        assertEquals(meanOf(scene, 110 until 200), meanOf(merged.picture, 110 until 200), 3.0)
        for (i in scene.pixels.indices) {
            assertTrue(grey(merged.picture.pixels[i]) >= grey(scene.pixels[i]) - 1, "Never darker, at $i")
        }
    }

    @Test
    fun autoTakesNightForADarkSceneAndHdrForAContrastyOne() = runTest {
        val dark = textured(120, 90, low = 2, high = 30, seed = 3)
        val contrasty = picture(120, 90) { x, _ -> if (x < 60) 3 else 252 }
        val ordinary = textured(120, 90, low = 70, high = 180, seed = 4)

        assertEquals(PhotoMode.NIGHT, processor.merge(List(4) { dark }, PhotoMode.AUTO, MediaOrientation.NORMAL)!!.look)
        assertEquals(PhotoMode.HDR, processor.merge(List(4) { contrasty }, PhotoMode.AUTO, MediaOrientation.NORMAL)!!.look)
        assertNull(processor.merge(List(4) { ordinary }, PhotoMode.AUTO, MediaOrientation.NORMAL)!!.look)
    }

    @Test
    fun faceRetouchSmoothsTheSkinOfTheFaceItFindsAndNothingElse() = runTest {
        val skin = noisy(picture(200, 240) { _, _ -> 0 }.recolour(0xFFC89678.toInt()), 12, seed = 5)
        val before = skin.pixels.copyOf()
        // Eyes 40 pixels apart, a third of the way down: the face spans the middle of the picture.
        val finder = FaceFinder { upright -> listOf(Eyes(upright.width / 2f, upright.height / 3f, upright.width / 5f)) }

        val changed = PhotoModeProcessor(finder, null).process(skin, PhotoMode.FACE_RETOUCH, MediaOrientation.NORMAL)

        assertTrue(changed)
        val inside = spread(skin, 90..110, 90..110)
        val was = spread(ArgbPicture(200, 240, before), 90..110, 90..110)
        assertTrue(inside < 0.6 * was, "The cheek varies $inside, from $was")
        for (y in 0 until 10) {
            for (x in 0 until 10) assertEquals(before[y * 200 + x], skin.pixels[y * 200 + x], "Outside the face, at $x,$y")
        }
    }

    @Test
    fun aFaceInARotatedPictureIsFoundWhereItIsStored() = runTest {
        // Stored turned a quarter anticlockwise, as a phone held upright stores a picture: the
        // stored picture's left edge is the upright picture's top.
        val stored = noisy(picture(240, 200) { _, _ -> 0 }.recolour(0xFFC89678.toInt()), 12, seed = 6)
        val before = stored.pixels.copyOf()
        val finder = FaceFinder { upright ->
            // The upright copy is 200 x 240 and the eyes sit near its top.
            assertEquals(true, upright.height > upright.width)
            listOf(Eyes(upright.width / 2f, upright.height / 5f, upright.width / 6f))
        }

        assertTrue(PhotoModeProcessor(finder, null).process(stored, PhotoMode.FACE_RETOUCH, MediaOrientation.ROTATE_90))

        // The face lies towards the stored picture's left, not its right.
        val left = changedCount(before, stored.pixels, 240, 0 until 120)
        val right = changedCount(before, stored.pixels, 240, 150 until 240)
        assertTrue(left > 100 && right == 0, "Changed $left on the left and $right on the right")
    }

    @Test
    fun backgroundBlurBlursOnlyBehindTheSubject() = runTest {
        val scene = picture(192, 128) { x, y -> if ((x / 2 + y / 2) % 2 == 0) 40 else 220 }
        val before = scene.pixels.copyOf()
        val finder = SubjectFinder { upright ->
            Matte(upright.width, upright.height, FloatArray(upright.width * upright.height) { i ->
                if (i % upright.width < upright.width / 2) 1f else 0f
            })
        }

        assertTrue(PhotoModeProcessor(null, finder).process(scene, PhotoMode.BACKGROUND_BLUR, MediaOrientation.NORMAL))

        assertTrue(spread(scene, 130..180, 20..100) < 10.0, "The background is blurred")
        for (y in 0 until 128) {
            for (x in 0 until 80) assertEquals(before[y * 192 + x], scene.pixels[y * 192 + x], "The subject is kept, at $x,$y")
        }
    }

    @Test
    fun withNothingToFindAOnePictureModeLeavesThePictureAsItIs() = runTest {
        val scene = textured(64, 48, low = 50, high = 200, seed = 7)
        val before = scene.pixels.copyOf()

        assertFalse(processor.process(scene, PhotoMode.FACE_RETOUCH, MediaOrientation.NORMAL))
        assertFalse(processor.process(scene, PhotoMode.BACKGROUND_BLUR, MediaOrientation.NORMAL))
        assertFalse(PhotoModeProcessor(FaceFinder { emptyList() }, SubjectFinder { null })
            .process(scene, PhotoMode.FACE_RETOUCH, MediaOrientation.NORMAL))
        assertTrue(before.contentEquals(scene.pixels))
    }

    @Test
    fun eachModeTakesTheFramesCameraViewTakes() {
        assertEquals(6, PhotoModeProcessor.frameCount(PhotoMode.NIGHT))
        assertEquals(4, PhotoModeProcessor.frameCount(PhotoMode.HDR))
        assertEquals(4, PhotoModeProcessor.frameCount(PhotoMode.AUTO))
        assertEquals(1, PhotoModeProcessor.frameCount(PhotoMode.FACE_RETOUCH))
        assertEquals(1, PhotoModeProcessor.frameCount(PhotoMode.BACKGROUND_BLUR))
    }

    @Test
    fun orientationsMapUprightPointsBackToWhereTheyAreStored() {
        for (orientation in MediaOrientation.entries) {
            val upright = orientation.toUpright(0.2f, 0.7f)
            val stored = orientation.toStored(upright.x, upright.y)
            assertEquals(0.2f, stored.x, 1e-6f, "$orientation")
            assertEquals(0.7f, stored.y, 1e-6f, "$orientation")
        }
    }

    // Pictures

    /** A grey picture whose value at each point [grey] gives. */
    private fun picture(width: Int, height: Int, grey: (x: Int, y: Int) -> Int): ArgbPicture =
        ArgbPicture(width, height, IntArray(width * height) { i ->
            val v = grey(i % width, i / width).coerceIn(0, 255)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        })

    /** A picture of random 8-pixel squares between [low] and [high], to line up on. */
    private fun textured(width: Int, height: Int, low: Int, high: Int, seed: Int): ArgbPicture {
        val random = Random(seed)
        val blocks = IntArray((width / 8 + 1) * (height / 8 + 1)) { random.nextInt(low, high + 1) }
        return picture(width, height) { x, y -> blocks[(y / 8) * (width / 8 + 1) + x / 8] }
    }

    /** [picture] with noise of up to [amount] either way added to each channel. */
    private fun noisy(picture: ArgbPicture, amount: Int, seed: Int): ArgbPicture {
        val random = Random(seed)
        return ArgbPicture(picture.width, picture.height, IntArray(picture.pixels.size) { i ->
            val p = picture.pixels[i]
            val n = random.nextInt(-amount, amount + 1)
            val r = (((p shr 16) and 0xFF) + n).coerceIn(0, 255)
            val g = (((p shr 8) and 0xFF) + n).coerceIn(0, 255)
            val b = ((p and 0xFF) + n).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        })
    }

    /** [picture] moved [dx] right and [dy] down, its edges repeated into the gap. */
    private fun shifted(picture: ArgbPicture, dx: Int, dy: Int): ArgbPicture =
        ArgbPicture(picture.width, picture.height, IntArray(picture.pixels.size) { i ->
            val x = (i % picture.width - dx).coerceIn(0, picture.width - 1)
            val y = (i / picture.width - dy).coerceIn(0, picture.height - 1)
            picture.pixels[y * picture.width + x]
        })

    /** This picture all in [colour]. */
    private fun ArgbPicture.recolour(colour: Int) = ArgbPicture(width, height, IntArray(pixels.size) { colour })

    // Measures

    private fun grey(pixel: Int): Int = StackedFrames.luma(pixel)

    private fun meanOf(picture: ArgbPicture, columns: IntRange = 0 until picture.width): Double {
        var sum = 0L
        var count = 0
        for (y in 0 until picture.height) {
            for (x in columns) {
                sum += grey(picture.pixels[y * picture.width + x])
                count++
            }
        }
        return sum / count.toDouble()
    }

    private fun rms(a: ArgbPicture, b: ArgbPicture): Double {
        var sum = 0.0
        for (i in a.pixels.indices) {
            val d = grey(a.pixels[i]) - grey(b.pixels[i])
            sum += d * d
        }
        return sqrt(sum / a.pixels.size)
    }

    /** The standard deviation of the red channel over [columns] and [rows]. */
    private fun spread(picture: ArgbPicture, columns: IntRange, rows: IntRange): Double {
        val values = rows.flatMap { y -> columns.map { x -> (picture.pixels[y * picture.width + x] shr 16) and 0xFF } }
        val mean = values.average()
        return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
    }

    /** How many pixels in [columns] differ between [before] and [after]. */
    private fun changedCount(before: IntArray, after: IntArray, width: Int, columns: IntRange): Int =
        before.indices.count { it % width in columns && before[it] != after[it] }
}
