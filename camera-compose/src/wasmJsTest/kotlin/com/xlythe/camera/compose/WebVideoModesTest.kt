package com.xlythe.camera.compose

import com.xlythe.camera.compose.web.WebCameraProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A browser camera's recordings at a steady frame rate and in slow motion, through the shared
 * session, on a canvas camera of a known rate: each frame's time is read back from the MP4.
 */
class WebVideoModesTest {
    /** A recording at a steady 24 frames a second from a 30-a-second camera is 24 a second, evenly. */
    @Test
    fun aSteadyRateIsEvenlyThatRate() = withCamera(30) { session, open, folder ->
        val rates = assertIs<Capability.Supported<List<Int>>>(open.capabilities.videoFrameRates).value
        assertEquals(listOf(24, 25, 30), rates)
        session.setVideoFrameRate(24)
        val path = "$folder/steady.mp4"
        val recording = session.startRecording(MediaDestination.File(path), RecordingOptions(audio = false))
        delay(RECORD_MILLIS)
        recording.stop()
        val info = assertNotNull(Mp4Info.read(path), "an MP4")
        val video = assertNotNull(info.video)
        val deltas = sampleDeltas(read(path))
        val period = video.timescale / 24
        val even = deltas.count { it == period }
        println("web-video-modes steady: ${video.sampleCount} frames, ${video.framesPerSecond} a second, " +
            "$even of ${deltas.size} a 24th apart, ${info.durationUs} µs")
        assertTrue(deltas.all { it % period == 0L }, "every frame on a tick of 24 a second: $deltas")
        assertTrue(even >= deltas.size * 0.9, "$even of ${deltas.size} a tick apart")
        assertTrue(video.framesPerSecond in 23.0..24.5, "${video.framesPerSecond} a second")
    }

    /**
     * Slow motion at 120 frames a second takes every frame of a 120-a-second camera and plays
     * them a thirtieth of a second apart, silently, where the browser reads a camera's track
     * frame by frame; elsewhere it's unsupported.
     */
    @Test
    fun slowMotionPlaysEachFrameAThirtiethApart() = withCamera(120) { session, open, folder ->
        val slow = open.capabilities.slowMotionFrameRates
        println("web-video-modes slow-motion capability $slow")
        if (slow !is Capability.Supported) {
            assertEquals(Capability.Unsupported, slow)
            return@withCamera
        }
        assertEquals(listOf(120), slow.value)
        session.setSlowMotionFrameRate(120)
        val path = "$folder/slow.mp4"
        val started = TimeSource.Monotonic.markNow()
        val recording = session.startRecording(MediaDestination.File(path), RecordingOptions(audio = true))
        delay(RECORD_MILLIS)
        recording.stop()
        val seconds = started.elapsedNow().inWholeMilliseconds / 1000.0
        val info = assertNotNull(Mp4Info.read(path), "an MP4")
        val video = assertNotNull(info.video)
        assertNull(info.audio, "slow motion has no sound")
        val deltas = sampleDeltas(read(path))
        val perSecond = video.sampleCount / seconds
        println("web-video-modes slow: ${video.sampleCount} frames in $seconds s, $perSecond a second, " +
            "played at ${video.framesPerSecond}, ${info.durationUs} µs long")
        assertTrue(deltas.all { it == video.timescale / 30L }, "each a thirtieth apart: ${deltas.toSet()}")
        assertTrue(perSecond >= 90, "$perSecond frames a second taken")
    }

    /** Opens a canvas camera of [rate] frames a second and runs [test] on it with a folder of its own. */
    private fun withCamera(
        rate: Int,
        test: suspend (CameraSession, CameraSessionState.Open, String) -> Unit,
    ): TestResult = runTest(timeout = 120.seconds) {
        withContext(Dispatchers.Default) {
            val camera = canvasCamera(CanvasPattern.BALL, 640, 480, rate)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val provider = WebCameraProvider(scope)
            val session = CameraSession(provider, scope, PermissionPrompt { provider.request(it) })
            val folder = "/video-modes-${++runs}"
            platformFileSystem.createDirectories(folder.toPath())
            try {
                assertEquals(PermissionStatus.GRANTED, session.requestPermission(Permission.CAMERA))
                val cameras = session.cameras.first { list -> list.isNotEmpty() && list.all { it.name != null } }
                val open = assertIs<CameraSessionState.Open>(session.open(cameras.first().id))
                test(session, open, folder)
            } finally {
                session.close()
                scope.cancel()
                endCanvasCamera(camera)
                platformFileSystem.deleteRecursively(folder.toPath())
            }
        }
    }

    private companion object {
        /** How long each recording records. */
        const val RECORD_MILLIS = 3_000L

        /** How many cameras the tests have opened, so each has a folder of its own. */
        var runs = 0

        /** The bytes of the page's file at [path]. */
        fun read(path: String): ByteArray = platformFileSystem.read(path.toPath()) { readByteArray() }

        /** The first track's time from each sample to the next, from its stts box, in its units. */
        fun sampleDeltas(movie: ByteArray): List<Long> {
            val at = (0..movie.size - 4).first { movie.decodeToString(it, it + 4) == "stts" }
            fun u32(offset: Int): Long = ((movie[offset].toLong() and 0xFF) shl 24) or
                ((movie[offset + 1].toLong() and 0xFF) shl 16) or ((movie[offset + 2].toLong() and 0xFF) shl 8) or
                (movie[offset + 3].toLong() and 0xFF)
            val entries = u32(at + 8).toInt()
            val deltas = mutableListOf<Long>()
            for (entry in 0 until entries) {
                val count = u32(at + 12 + entry * 8).toInt()
                val delta = u32(at + 16 + entry * 8)
                repeat(count) { deltas += delta }
            }
            // The last frame's own length is a guess, not a gap between two.
            return deltas.dropLast(1)
        }
    }
}
