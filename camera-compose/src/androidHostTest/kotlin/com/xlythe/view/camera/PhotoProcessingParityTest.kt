package com.xlythe.view.camera

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.PhotoMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.random.Random
import com.xlythe.camera.compose.photo.SkinSmoothing as SharedSkinSmoothing
import com.xlythe.camera.compose.photo.StackedFrames as SharedStackedFrames
import com.xlythe.camera.compose.photo.StillBlur as SharedStillBlur
import com.xlythe.camera.compose.photo.ToneMapping as SharedToneMapping

/**
 * camera-compose's own photo processing, which every platform but Android runs, against
 * camera-view's, which Android runs, on the same pixels: each step gives the same numbers, so
 * a mode's pictures are the same wherever they're taken. In camera-view's package, which its
 * processing is private to.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PhotoProcessingParityTest {
    @Test
    fun framesAreMeasuredLinedUpAndAveragedAlike() {
        val frames = (0 until 5).map { scene(320, 240, seed = it, dx = it * 3 - 4, dy = 2 - it) }
        val java = frames.map { StackedFrames.luma(it, 320, 240) }
        val shared = frames.map { SharedStackedFrames.luma(it, 320, 240) }
        for (i in frames.indices) {
            assertArrayEquals(java[i].values, shared[i].values)
            assertArrayEquals(StackedFrames.half(java[i]).values, SharedStackedFrames.half(shared[i]).values)
            assertEquals(StackedFrames.sharpness(java[i]), SharedStackedFrames.sharpness(shared[i]), 0.0)
        }
        val reference = StackedFrames.sharpest(java.toTypedArray())
        assertEquals(reference, SharedStackedFrames.sharpest(shared))
        for (i in frames.indices) {
            assertArrayEquals(
                StackedFrames.shift(java[reference], java[i], StackedFrames.MAX_SHIFT),
                SharedStackedFrames.shift(shared[reference], shared[i], SharedStackedFrames.MAX_SHIFT))
            assertArrayEquals(
                StackedFrames.search(java[reference], java[i], 1, -1, 3, 2),
                SharedStackedFrames.search(shared[reference], shared[i], 1, -1, 3, 2))
        }
        assertArrayEquals(
            StackedFrames.refineRegion(java[reference], 2.5f, 800, 600),
            SharedStackedFrames.refineRegion(shared[reference], 2.5f, 800, 600))

        val javaAverage = StackedFrames.Accumulator(frames[0].copyOf(), 320, 240)
        val sharedAverage = SharedStackedFrames.Accumulator(frames[0].copyOf(), 320, 240)
        val valid = BooleanArray(320 * 240) { it % 11 != 0 }
        for (frame in frames.drop(1)) {
            javaAverage.add(frame, valid)
            sharedAverage.add(frame, valid)
        }
        assertArrayEquals(javaAverage.average(), sharedAverage.average())
    }

    @Test
    fun scenesAreMeasuredAndToneMappedAlike() {
        for ((low, high) in listOf(2 to 40, 60 to 190, 3 to 252, 20 to 120)) {
            val pixels = scene(300, 200, seed = low, low = low, high = high)
            val java = StackedFrames.luma(pixels, 300, 200)
            val shared = SharedStackedFrames.luma(pixels, 300, 200)

            val javaScene = ToneMapping.measure(java)
            val sharedScene = SharedToneMapping.measure(shared)
            assertEquals(javaScene.mean, sharedScene.mean, 0f)
            assertEquals(javaScene.highlights, sharedScene.highlights, 0f)
            assertEquals(javaScene.shadows, sharedScene.shadows, 0f)
            assertEquals(javaScene.stops, sharedScene.stops, 0f)
            assertEquals(cameraViewMode(SharedToneMapping.chooseForAuto(sharedScene)), ToneMapping.chooseForAuto(javaScene))

            val gain = ToneMapping.nightGain(javaScene)
            assertEquals(gain, SharedToneMapping.nightGain(sharedScene), 0f)
            val javaNight = pixels.copyOf().also { ToneMapping.brighten(it, 0, it.size, gain) }
            val sharedNight = pixels.copyOf().also { SharedToneMapping.brighten(it, 0, it.size, gain) }
            assertArrayEquals(javaNight, sharedNight)

            val javaMap = ToneMapping.LocalToneMap(java)
            val sharedMap = SharedToneMapping.LocalToneMap(shared)
            assertEquals(javaMap.shadowLift, sharedMap.shadowLift, 0f)
            // Two strips, as the merge maps them.
            val javaHdr = pixels.copyOf()
            val sharedHdr = pixels.copyOf()
            for (top in listOf(0, 120)) {
                val rows = minOf(120, 200 - top)
                val javaStrip = javaHdr.copyOfRange(top * 300, (top + rows) * 300)
                val sharedStrip = sharedHdr.copyOfRange(top * 300, (top + rows) * 300)
                javaMap.apply(javaStrip, 300, top, rows, 200)
                sharedMap.apply(sharedStrip, 300, top, rows, 200)
                assertArrayEquals("Strip at $top of $low..$high", javaStrip, sharedStrip)
            }
        }
    }

    @Test
    fun skinIsSmoothedAlike() {
        val random = Random(9)
        val pixels = IntArray(180 * 220) {
            val n = random.nextInt(-14, 15)
            (0xFF shl 24) or ((200 + n) shl 16) or ((150 + n) shl 8) or (120 + n)
        }
        for (down in listOf(0, 90, 180, 270)) {
            val java = pixels.copyOf()
            val shared = pixels.copyOf()
            SkinSmoothing.smooth(java, 180, 220, 10, 20, SkinSmoothing.Face(95f, 90f, 44f, down))
            SharedSkinSmoothing.smooth(shared, 180, 220, 10, 20, SharedSkinSmoothing.Face(95f, 90f, 44f, down))
            assertArrayEquals("Face looking $down", java, shared)
        }
    }

    @Test
    fun backgroundsAreBlurredAlike() {
        val pixels = scene(192, 144, seed = 4, low = 20, high = 230)
        val size = StillBlur.reducedSize(192, 144)
        assertArrayEquals(size, SharedStillBlur.reducedSize(192, 144))
        val reduced = scene(size[0], size[1], seed = 5, low = 20, high = 230)
        val javaBlurred = StillBlur.blur(reduced, size[0], size[1])
        val sharedBlurred = SharedStillBlur.blur(reduced, size[0], size[1])
        assertArrayEquals(javaBlurred, sharedBlurred)

        val confidence = FloatArray(64 * 48) { (it % 64) / 63f }
        for (orientation in MediaOrientation.entries) {
            val exif = orientation.ordinal + 1
            val java = pixels.copyOf()
            val shared = pixels.copyOf()
            StillBlur.composite(java, 192, 0, 144, 144, javaBlurred, size[0], size[1],
                StillBlur.Mask(64, 48, confidence, exif))
            SharedStillBlur.composite(shared, 192, 0, 144, 144, sharedBlurred, size[0], size[1],
                SharedStillBlur.Mask(64, 48, confidence, orientation))
            assertArrayEquals("Orientation $orientation", java, shared)
        }
    }

    /** camera-view's number for the look auto chose, or none. */
    private fun cameraViewMode(mode: PhotoMode?): Int = when (mode) {
        PhotoMode.NIGHT -> CameraView.PhotoMode.NIGHT
        PhotoMode.HDR -> CameraView.PhotoMode.HDR
        null -> CameraView.PhotoMode.NONE
        else -> error("Auto never chooses $mode")
    }

    /**
     * A grey-ish picture of random blocks between [low] and [high], tinted so its channels
     * differ, moved [dx] across and [dy] down, with a little noise of its own.
     */
    private fun scene(
        width: Int,
        height: Int,
        seed: Int,
        dx: Int = 0,
        dy: Int = 0,
        low: Int = 30,
        high: Int = 220,
    ): IntArray {
        val blocks = Random(42).let { r -> IntArray(64 * 64) { r.nextInt(low, high + 1) } }
        val noise = Random(seed)
        return IntArray(width * height) { i ->
            val x = (i % width - dx).coerceIn(0, width - 1)
            val y = (i / width - dy).coerceIn(0, height - 1)
            val v = blocks[(y / 9 % 64) * 64 + x / 9 % 64]
            val n = noise.nextInt(-3, 4)
            val r = (v + n).coerceIn(0, 255)
            val g = (v * 9 / 10 + n).coerceIn(0, 255)
            val b = (v * 4 / 5 + n).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
