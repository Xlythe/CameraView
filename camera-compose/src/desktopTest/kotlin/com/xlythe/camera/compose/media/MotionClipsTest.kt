package com.xlythe.camera.compose.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The frames motion photos keep: what they're shrunk to, and what that costs. */
class MotionClipsTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    @Test
    fun framesAreKeptAtNoMoreThanAClipsLines() {
        assertEquals(640 to 480, keptSize(640, 480))
        assertEquals(1920 to 1080, keptSize(1920, 1080))
        assertEquals(1920 to 1080, keptSize(3840, 2160))
        assertEquals(1440 to 1080, keptSize(4032, 3024))
        assertEquals(1080 to 1920, keptSize(2160, 3840))
    }

    @Test
    fun aCropIsScaledWithItsFrameAndGrownToWholePixels() {
        val crop = CropRect(left = 480, top = 1, width = 2880, height = 2159)
        assertEquals(crop, crop.scaled(1.0, 1.0))
        assertEquals(CropRect(240, 0, 1440, 1080), crop.scaled(0.5, 0.5))
    }

    /**
     * A kept frame is I420: 1080p's takes 3.1 MB to BGRA's 8.3 MB, and a 4K camera's is shrunk to
     * 1080p, so a second and a half of them at 15 a second takes about 71 MB at most.
     */
    @Test
    fun aKeptFrameIsI420AtMost1080Lines() {
        FrameShrinker(runtime).use { shrinker ->
            for ((width, height) in listOf(1920 to 1080, 3840 to 2160)) {
                val frame = syntheticFrame(runtime, width, height, "BGRA", quadrants(width, height))
                val kept = frame.use { assertNotNull(shrinker.shrink(it.sample, width, height), "${width}x$height") }
                kept.use {
                    val format = assertNotNull(VideoFormat.parse(it.caps))
                    assertEquals("I420" to (1920 to 1080), format.format to (format.width to format.height))
                    val bytes = it.read { _, size -> size }
                    assertEquals(1920L * 1080 * 3 / 2, bytes)
                    val frames = (MotionClips.PRE_ROLL_NANOS * MotionClips.MAX_FPS / 1_000_000_000L) + 1
                    println("DESKTOP motion photo kept frame from ${width}x$height BGRA " +
                        "(${width.toLong() * height * 4} bytes): $bytes bytes, $frames kept: ${bytes * frames} bytes")
                    assertTrue(bytes * frames < 75_000_000L)
                }
            }
        }
    }
}
