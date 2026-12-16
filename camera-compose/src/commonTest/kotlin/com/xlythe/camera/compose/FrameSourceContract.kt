package com.xlythe.camera.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What every platform's frame source does, run against each platform's real one: the Android
 * bridge's, AVFoundation's and GStreamer's, each fed by a camera of the test's that streams one
 * solid colour. A platform's test extends this and says how to make that camera.
 */
@OptIn(ExperimentalAtomicApi::class)
internal abstract class FrameSourceContract : PlatformTest() {
    /** A camera streaming [colour] through a platform's real frame source. */
    interface ContractCamera : AutoCloseable {
        /** The platform's frame source, fed by this camera. */
        val source: FrameSource

        /** The frames' width as the camera streams them. */
        val width: Int

        /** The frames' height as the camera streams them. */
        val height: Int

        /** The turn the frames should say they need. */
        val rotationDegrees: Int

        /** Whether the frames should say they're shown mirrored. */
        val mirrored: Boolean

        /** The colour every frame is, as red, green and blue. */
        val colour: Triple<Int, Int, Int>

        /** About how many frames a second it streams. */
        val framesPerSecond: Int

        /** How many frames it has streamed so far, as a preview would have them. */
        val streamed: Int

        /**
         * Whether its frames say how many the analyzer missed, as a real camera's do where the
         * platform numbers them; a test's stand-in that hands frames straight over doesn't.
         */
        val countsDroppedFrames: Boolean
            get() = false

        /** Now, on the clock the frames are stamped on. */
        fun nowNanos(): Long
    }

    /** Starts a camera for one test, which the test closes. */
    abstract fun startCamera(): ContractCamera

    /** What an analyzer saw of one frame, read inside its call. */
    data class Seen(
        val width: Int,
        val height: Int,
        val format: FrameFormat,
        val rotationDegrees: Int,
        val mirrored: Boolean,
        val timestampNanos: Long,
        val strides: List<Pair<Int, Int>>,
        val colour: Triple<Int, Int, Int>,
        val droppedFrames: Int,
    )

    @Test
    fun framesComeAsAskedInEachLayout() = runOnCamera { camera ->
        for (format in FrameFormat.entries) {
            val seen = analyze(camera, FrameOptions(format), frames = 3)
            for (frame in seen) {
                assertEquals(format, frame.format, "$frame")
                assertEquals(camera.width to camera.height, frame.width to frame.height, "$frame")
                assertEquals(camera.rotationDegrees, frame.rotationDegrees, "$frame")
                assertEquals(camera.mirrored, frame.mirrored, "$frame")
                assertClose(camera.colour, frame.colour, "$frame")
            }
        }
    }

    @Test
    fun aBoundKeepsFramesSmall() = runOnCamera { camera ->
        val bound = maxOf(camera.width, camera.height) / 2
        for (format in FrameFormat.entries) {
            val frame = analyze(camera, FrameOptions(format, maxDimension = bound), frames = 2).last()
            assertTrue(maxOf(frame.width, frame.height) <= bound, "$frame within $bound")
            assertTrue(maxOf(frame.width, frame.height) >= bound / 2, "$frame near $bound")
            val shape = camera.width.toFloat() / camera.height
            assertTrue(abs(frame.width.toFloat() / frame.height - shape) < 0.1f, "$frame's shape")
            assertClose(camera.colour, frame.colour, "$frame")
        }
    }

    @Test
    fun timestampsGrowOnTheCamerasClock() = runOnCamera { camera ->
        val seen = analyze(camera, FrameOptions(), frames = 10)
        val stamps = seen.map { it.timestampNanos }
        assertEquals(stamps.sorted().distinct(), stamps, "strictly growing")
        val age = camera.nowNanos() - stamps.last()
        assertTrue(age in 0..1_000_000_000L, "the last frame is ${age / 1_000_000} ms old")
    }

    @Test
    fun aSlowAnalyzerGetsTheNewestFrameAndTheCameraRunsOn() = runOnCamera { camera ->
        val stall = 400.milliseconds
        val interval = 1_000_000_000L / camera.framesPerSecond
        val stalledUntil = AtomicReference(0L)
        val streamedBefore = AtomicReference(0)
        val streamedDuring = AtomicReference(0)
        val seen = analyze(camera, FrameOptions(), frames = 2) { index ->
            if (index == 0) {
                streamedBefore.store(camera.streamed)
                val mark = TimeSource.Monotonic.markNow()
                while (mark.elapsedNow() < stall) {
                    // The analyzer is busy, as a detector is.
                }
                streamedDuring.store(camera.streamed - streamedBefore.load())
                stalledUntil.store(camera.nowNanos())
            }
        }
        val next = seen[1]
        val late = stalledUntil.load() - next.timestampNanos
        assertTrue(late < 3 * interval,
            "the frame after the stall is ${late / 1_000_000} ms older than its end")
        val expected = camera.framesPerSecond * stall.inWholeMilliseconds / 1000
        assertTrue(streamedDuring.load() >= expected / 2,
            "the camera streamed ${streamedDuring.load()} of about $expected frames meanwhile")
        assertEquals(0, seen[0].droppedFrames, "the first frame counts from itself")
        if (camera.countsDroppedFrames) {
            // The frames streamed during the stall, give or take one at either end.
            assertTrue(next.droppedFrames in streamedDuring.load() - 2..streamedDuring.load() + 2,
                "${next.droppedFrames} dropped while ${streamedDuring.load()} streamed")
        }
    }

    @Test
    fun nothingComesOnceClosed() = runOnCamera { camera ->
        val calls = AtomicReference(0)
        val gate = FrameGate({ calls.store(calls.load() + 1) }, CompletableDeferred())
        val started = camera.source.start(FrameOptions(), gate)
        withTimeout(10.seconds) { while (calls.load() < 2) delay(5) }
        started.close()
        gate.close()
        val after = calls.load()
        delay(300)
        assertEquals(after, calls.load(), "frames after the source closed")
    }

    /** Runs [block] in real time with a camera that's closed afterwards. */
    private fun runOnCamera(block: suspend (ContractCamera) -> Unit) = runTest(timeout = 60.seconds) {
        withContext(Dispatchers.Default) {
            val camera = startCamera()
            try {
                block(camera)
            } finally {
                camera.close()
            }
        }
    }

    /**
     * Analyzes [camera]'s frames in [options] until [frames] have come, calling [during] with
     * each frame's index inside its call, and returns what the analyzer saw of each.
     */
    private suspend fun analyze(
        camera: ContractCamera,
        options: FrameOptions,
        frames: Int,
        during: (Int) -> Unit = {},
    ): List<Seen> {
        val seen = AtomicReference(emptyList<Seen>())
        val gate = FrameGate({ frame ->
            val now = seen.load()
            if (now.size < frames) {
                seen.store(now + read(frame))
                during(now.size)
            }
        }, CompletableDeferred())
        val started = camera.source.start(options, gate)
        try {
            withTimeout(20.seconds) { while (seen.load().size < frames) delay(5) }
        } finally {
            started.close()
            gate.close()
        }
        return seen.load()
    }

    /** What [frame] says of itself, and the colour at its middle. */
    private fun read(frame: CameraFrame): Seen {
        val planes = frame.planes
        val bytes = planes.map { plane -> ByteArray(plane.size).also { plane.copyTo(it) } }
        val x = frame.width / 2
        val y = frame.height / 2
        val colour = when (frame.format) {
            FrameFormat.BGRA_8888 -> {
                val at = y * planes[0].rowStride + x * planes[0].pixelStride
                Triple(bytes[0][at + 2].u, bytes[0][at + 1].u, bytes[0][at].u)
            }
            FrameFormat.YUV_420 -> {
                val luma = bytes[0][y * planes[0].rowStride + x * planes[0].pixelStride].u
                val cb = bytes[1][(y / 2) * planes[1].rowStride + (x / 2) * planes[1].pixelStride].u
                val cr = bytes[2][(y / 2) * planes[2].rowStride + (x / 2) * planes[2].pixelStride].u
                Triple(
                    (luma + 1.402 * (cr - 128)).toInt(),
                    (luma - 0.344136 * (cb - 128) - 0.714136 * (cr - 128)).toInt(),
                    (luma + 1.772 * (cb - 128)).toInt())
            }
        }
        return Seen(
            frame.width, frame.height, frame.format, frame.rotationDegrees, frame.mirrored,
            frame.timestampNanos, planes.map { it.rowStride to it.pixelStride }, colour,
            frame.droppedFrames)
    }

    /** Asserts [actual] is [expected], give or take what YUV and video ranges lose. */
    private fun assertClose(
        expected: Triple<Int, Int, Int>,
        actual: Triple<Int, Int, Int>,
        message: String,
    ) {
        val off = maxOf(
            abs(expected.first - actual.first), abs(expected.second - actual.second),
            abs(expected.third - actual.third))
        assertTrue(off <= COLOUR_TOLERANCE, "$actual is not $expected: $message")
    }

    /** A byte as 0 to 255. */
    private val Byte.u: Int
        get() = toInt() and 0xFF

    private companion object {
        /**
         * How far a channel may be off: a camera's YUV may be video range where the conversion
         * assumes full, and 4:2:0 rounds.
         */
        const val COLOUR_TOLERANCE = 24
    }
}
