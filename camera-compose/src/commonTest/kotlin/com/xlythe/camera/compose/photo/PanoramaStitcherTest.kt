package com.xlythe.camera.compose.photo

import com.xlythe.camera.compose.PanoramaProgress
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.roundToInt
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Stitches synthetic turns, frames a camera turning on the spot inside a known scene would see,
 * and holds the panorama against the scene: it must match within a few levels everywhere, the
 * seams included, where a misplaced frame would show twice.
 */
class PanoramaStitcherTest {
    /** The frames' width: 320 pixels, 60 degrees across. */
    private val frameWidth = 320

    /** The frames' height. */
    private val frameHeight = 180

    /** Their focal length, in pixels. */
    private val focal = frameWidth / 2.0 / tan(30 * PI / 180)

    /** A frame's reach either way along a turn across, on the cylinder. */
    private val halfExtent = focal * atan(frameWidth / 2.0 / focal)

    /** Thirty frames a second. */
    private val frameNanos = 33_333_333L

    private fun degrees(value: Double) = value * PI / 180

    /**
     * Turns across [pan] from [from] to [to] degrees in [step] degree frames, each brightened by
     * [gain] of its index and lifted by [lift] of it, turned and mirrored into buffers as given,
     * and returns the stitcher and every progress it reported.
     */
    private fun turn(
        pan: SyntheticPan,
        from: Double,
        to: Double,
        step: Double,
        rotation: Int = 0,
        mirrored: Boolean = false,
        down: Boolean = false,
        gain: (Int) -> Double = { 1.0 },
        lift: (Int) -> Double = { 0.0 },
        maxLines: Int? = null,
        width: Int = frameWidth,
        height: Int = frameHeight,
    ): Pair<PanoramaStitcher, List<PanoramaProgress>> {
        val stitcher = PanoramaStitcher(pan.fieldOfView(maxOf(width, height)), maxLines)
        val progress = mutableListOf<PanoramaProgress>()
        val count = (abs(to - from) / step).roundToInt()
        val direction = if (to >= from) 1 else -1
        for (i in 0..count) {
            val yaw = degrees(from + direction * i * step)
            val view = pan.view(width, height, yaw, lift(i), down)
            val uprightWidth = width
            val frame = SyntheticPan.frame(
                view, uprightWidth, height, rotation, mirrored, gain(i), i * frameNanos)
            progress += stitcher.add(frame)
            if (stitcher.complete) break
        }
        return stitcher to progress
    }

    /**
     * Checks [fit] has every frame where it belongs: brightness within a few levels on average and
     * in every column, the seams included, where a misplaced frame would show its edges twice.
     */
    private fun assertPlaced(fit: Fit, mean: Double = 2.0, column: Double = 6.0) {
        assertTrue(fit.meanError < mean, "$fit")
        assertTrue(fit.columnErrors.max() < column, "$fit")
        // Colour, kept at a quarter of the pixels, differs at every edge, but no more.
        assertTrue(fit.colourError < 10.0, "$fit")
    }

    /** Where a turn across from [fromDegrees] starts in [pan]'s scene, and its top. */
    private fun expectedCorner(pan: SyntheticPan, fromDegrees: Double): Pair<Int, Int> =
        (degrees(fromDegrees) * focal - halfExtent).roundToInt() to ((pan.height - frameHeight) / 2)

    @Test
    fun aTurnIsStitchedBackIntoTheSceneItCameFrom() {
        val pan = SyntheticPan(1400, 260, focal)
        val (stitcher, progress) = turn(pan, from = 40.0, to = 160.0, step = 1.0)
        val picture = assertNotNull(stitcher.stitch())
        val (left, top) = expectedCorner(pan, 40.0)
        val fit = Fit.of(picture, pan, left, top, radius = 40)
        println("across: ${picture.width}x${picture.height} $fit")
        // 120 degrees of turn and a frame's reach, less what the cylinder's ends curve away.
        val length = (degrees(120.0) * focal + 2 * halfExtent)
        assertTrue(picture.width > length * 0.9 && picture.width <= length + 2, "width ${picture.width} of $length")
        // The cylinder's ends curve in past the frames' corners, which the crop leaves out.
        assertTrue(picture.height >= frameHeight * 0.85, "height ${picture.height}")
        assertPlaced(fit)
        assertTrue(progress.last().sweep > 0.25f, "${progress.last()}")
        assertFalse(progress.any { it.tooFast || it.offLine }, "$progress")
    }

    @Test
    fun aTurnTheOtherWayIsStitchedTheSameWay() {
        val pan = SyntheticPan(1400, 260, focal)
        val (stitcher, _) = turn(pan, from = 160.0, to = 40.0, step = 1.0)
        val picture = assertNotNull(stitcher.stitch())
        val (left, top) = expectedCorner(pan, 40.0)
        val fit = Fit.of(picture, pan, left, top, radius = 40)
        println("back: ${picture.width}x${picture.height} $fit")
        assertPlaced(fit)
    }

    @Test
    fun framesTurnedAndMirroredInTheirBuffersStitchUprightAsTheViewfinderShowsThem() {
        val pan = SyntheticPan(1400, 260, focal)
        for ((rotation, mirrored) in listOf(90 to true, 270 to false, 180 to true)) {
            val (stitcher, _) = turn(pan, from = 40.0, to = 110.0, step = 1.0, rotation, mirrored)
            val picture = assertNotNull(stitcher.stitch())
            val (left, top) = expectedCorner(pan, 40.0)
            val fit = Fit.of(picture, pan, left, top, radius = 40)
            println("turned $rotation mirrored $mirrored: ${picture.width}x${picture.height} $fit")
            assertPlaced(fit)
        }
    }

    @Test
    fun aTurnUpAndDownRunsDownThePicture() {
        // The scene runs down, the camera turning about a level axis.
        val pan = SyntheticPan(400, 1400, focal)
        val stitcher = PanoramaStitcher(pan.fieldOfView(frameWidth), null)
        for (i in 0..80) {
            val view = pan.view(frameWidth, frameHeight, degrees(40.0 + i), 0.0, down = true)
            stitcher.add(SyntheticPan.frame(view, frameWidth, frameHeight, nanos = i * frameNanos))
        }
        val picture = assertNotNull(stitcher.stitch())
        assertTrue(picture.height > picture.width, "${picture.width}x${picture.height}")
        val downExtent = focal * atan(frameHeight / 2.0 / focal)
        val left = (pan.width - frameWidth) / 2
        val top = (degrees(40.0) * focal - downExtent).roundToInt()
        val fit = Fit.of(picture, pan, left, top, radius = 40, down = true)
        println("down: ${picture.width}x${picture.height} $fit")
        assertPlaced(fit)
    }

    @Test
    fun exposureThatFollowsTheSceneIsEvenedOut() {
        val pan = SyntheticPan(1400, 260, focal)
        // The camera darkens by a third over the turn, as it would turning towards a window.
        val (stitcher, _) = turn(pan, from = 40.0, to = 140.0, step = 1.0, gain = { 1.0 - 0.0033 * it })
        val picture = assertNotNull(stitcher.stitch())
        val (left, top) = expectedCorner(pan, 40.0)
        val fit = Fit.of(picture, pan, left, top, radius = 40)
        println("exposure: $fit")
        assertPlaced(fit)
    }

    @Test
    fun driftOffTheLineIsReportedAndCroppedOff() {
        val pan = SyntheticPan(1400, 300, focal)
        // Drifts down by up to 15% of the frame and back.
        val drift = { i: Int -> frameHeight * 0.15 * kotlin.math.sin(i / 100.0 * PI) }
        val (stitcher, progress) = turn(pan, from = 40.0, to = 140.0, step = 1.0, lift = drift)
        assertTrue(progress.any { it.offLine }, "never off the line")
        assertFalse(progress.first().offLine)
        assertFalse(progress.last().offLine)
        val picture = assertNotNull(stitcher.stitch())
        // What the drift left uncovered is cropped off.
        assertTrue(picture.height < frameHeight * 0.92, "height ${picture.height}")
        val (left, top) = expectedCorner(pan, 40.0)
        val fit = Fit.of(picture, pan, left, top + 15, radius = 40)
        println("drift: ${picture.width}x${picture.height} $fit")
        assertPlaced(fit)
    }

    @Test
    fun turningTooFastIsReportedAndSlowingDownCarriesOn() {
        val pan = SyntheticPan(1600, 260, focal)
        val stitcher = PanoramaStitcher(pan.fieldOfView(frameWidth), null)
        val progress = mutableListOf<PanoramaProgress>()
        var yaw = 40.0
        for (i in 0..90) {
            // Three degrees a frame, 90 a second, for a stretch in the middle.
            yaw += if (i in 30..40) 3.0 else 1.0
            val view = pan.view(frameWidth, frameHeight, degrees(yaw), 0.0)
            progress += stitcher.add(SyntheticPan.frame(view, frameWidth, frameHeight, nanos = i * frameNanos))
        }
        assertTrue(progress.subList(31, 41).any { it.tooFast }, "${progress.subList(31, 41)}")
        assertFalse(progress.last().tooFast)
        val picture = assertNotNull(stitcher.stitch())
        val (left, top) = expectedCorner(pan, 41.0)
        val fit = Fit.of(picture, pan, left, top, radius = 40)
        println("fast: ${picture.width}x${picture.height} $fit")
        assertPlaced(fit)
    }

    @Test
    fun aCameraThatNeverTurnsKeepsItsFirstFrame() {
        val pan = SyntheticPan(1400, 260, focal)
        val (stitcher, progress) = turn(pan, from = 60.0, to = 60.0, step = 1.0)
        assertEquals(0f, progress.last().sweep)
        val picture = assertNotNull(stitcher.stitch())
        assertTrue(picture.width > frameWidth * 0.8 && picture.width <= frameWidth + 2, "${picture.width}")
        val (left, top) = expectedCorner(pan, 60.0)
        val fit = Fit.of(picture, pan, left, top, radius = 40)
        assertPlaced(fit)
    }

    @Test
    fun aWholeTurnFinishesByItself() {
        val around = (2 * PI * focal).roundToInt()
        val pan = SyntheticPan(around, 260, around / (2 * PI), wraps = true)
        val (stitcher, progress) = turn(pan, from = 30.0, to = 420.0, step = 1.0)
        assertTrue(stitcher.complete)
        assertEquals(1f, progress.last().sweep)
        // Finished once a frame's far edge came round to the first's: 300 degrees of turn.
        val turned = progress.size - 1
        assertTrue(turned in 295..310, "turned $turned")
        val picture = assertNotNull(stitcher.stitch())
        // A whole turn, less what the crop leaves of the ends' curves.
        assertTrue(picture.width >= around * 0.97 && picture.width <= around + 2, "${picture.width} of $around")
    }

    @Test
    fun aPanoramaIsKeptToItsLines() {
        val pan = SyntheticPan(1400, 260, focal)
        val (stitcher, _) = turn(pan, from = 40.0, to = 100.0, step = 1.0, maxLines = 90)
        val picture = assertNotNull(stitcher.stitch())
        assertTrue(picture.height <= 90, "${picture.height}")
        assertTrue(picture.height >= 90 * 0.85, "${picture.height}")
    }

    @Test
    fun theCheckSeesAFrameMisplacedByTwoPixels() {
        // The scene itself, with a strip in the middle blended with itself two pixels over, as a
        // seam between two misplaced frames is.
        val pan = SyntheticPan(1400, 260, focal)
        val width = 600
        val height = 150
        val pixels = IntArray(width * height) { pan.scene[(50 + it / width) * pan.width + 100 + it % width] }
        for (y in 0 until height) {
            for (x in 300 until 320) {
                val a = pan.scene[(50 + y) * pan.width + 100 + x]
                val b = pan.scene[(50 + y) * pan.width + 102 + x]
                pixels[y * width + x] = SyntheticPan.rgb(
                    (((a shr 16) and 0xFF) + ((b shr 16) and 0xFF)) / 2,
                    (((a shr 8) and 0xFF) + ((b shr 8) and 0xFF)) / 2,
                    ((a and 0xFF) + (b and 0xFF)) / 2)
            }
        }
        val fit = Fit.of(ArgbPicture(width, height, pixels), pan, 100, 50, radius = 40)
        assertTrue(fit.meanError < 1.0, "$fit")
        assertTrue(fit.columnErrors.max() >= 6.0, "$fit")
    }

    @Test
    fun withoutFramesNothingIsStitched() {
        assertNull(PanoramaStitcher(60f, null).stitch())
    }
}
