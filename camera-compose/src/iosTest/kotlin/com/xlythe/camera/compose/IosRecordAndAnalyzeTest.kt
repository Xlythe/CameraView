@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import com.xlythe.camera.compose.Devices.wide
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import okio.Path
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.loadTracksWithMediaType
import platform.AVFoundation.naturalSize
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Recording while frames are analyzed, and analyzing while a recording runs, through the
 * provider's own open and the session's own commands, on a session that takes one video data
 * output at a time, as a phone's may. Each order records a playable movie and analyzes frames
 * from the same stream, and neither is refused.
 */
class IosRecordAndAnalyzeTest {
    @Test
    fun aRecordingStartsWhileFramesAreAnalyzed() = withCamera { session, output ->
        val analysis = analyze(session)
        analysis.awaitFrames(3)
        val recording = session.startRecording(
            MediaDestination.File(file("during-analysis.mov")), RecordingOptions(audio = false))
        val before = analysis.count()
        delay(RECORD_MILLIS)
        recording.stop()
        assertTrue(analysis.count() > before, "analysis goes on while recording")
        analysis.stop()
        assertEquals(1, output.adds.size, "one output for both")
        assertEquals(0, output.refusals)
    }

    @Test
    fun framesAreAnalyzedWhileARecordingRuns() = withCamera { session, output ->
        val recording = session.startRecording(
            MediaDestination.File(file("before-analysis.mov")), RecordingOptions(audio = false))
        val analysis = analyze(session)
        analysis.awaitFrames(3)
        delay(RECORD_MILLIS)
        analysis.stop()
        recording.stop()
        assertEquals(1, output.adds.size, "one output for both")
        assertEquals(0, output.refusals)
    }

    /** Analyzes [session]'s frames until stopped, keeping each one's timestamp. */
    private fun CameraTest.analyze(session: CameraSession): Analysis {
        val seen = Stamps()
        val job = scope.launch {
            session.analyzeFrames(FrameOptions(format = FrameFormat.BGRA_8888)) { frame ->
                seen.add(frame.timestampNanos)
            }
        }
        return Analysis(seen, job, made)
    }

    /** One analysis, and what it has seen. */
    private class Analysis(
        /** The timestamps of the frames analyzed. */
        private val seen: Stamps,
        /** The analysis's coroutine. */
        private val job: Job,
        /** The timestamps of every frame the camera made. */
        private val made: Stamps,
    ) {
        /** How many frames have been analyzed. */
        fun count(): Int = seen.toList().size

        /** Waits for [frames] frames to be analyzed. */
        suspend fun awaitFrames(frames: Int) = withTimeout(10_000) {
            while (count() < frames) delay(10)
        }

        /** Stops analyzing, and checks every frame analyzed is one the camera made. */
        suspend fun stop() {
            job.cancelAndJoin()
            val made = made.toList().toSet()
            assertTrue(seen.toList().all { it in made }, "analyzed frames are the camera's")
        }
    }

    /** What a test has while its camera is open. */
    private class CameraTest(
        /** Where the test's coroutines run. */
        val scope: CoroutineScope,
        /** The folder its files go in. */
        val folder: Path,
        /** The timestamps of every frame the camera made. */
        val made: Stamps,
    ) {
        /** A file in the test's folder. */
        fun file(name: String): String = (folder / name).toString()
    }

    /**
     * Opens a camera whose session takes one video data output at a time and streams synthetic
     * frames live through it, runs [test] with it, and checks each movie the test recorded plays.
     */
    private fun withCamera(test: suspend CameraTest.(CameraSession, FakeVideoDataOutput) -> Unit) =
        runBlocking {
            val folder = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "shared-${NSUUID().UUIDString}"
            FileSystem.SYSTEM.createDirectories(folder)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val output = FakeVideoDataOutput()
            val made = Stamps()
            val streaming = output.streamLive(scope, WIDTH, HEIGHT, made)
            val system = FakeCaptureSystem(listOf(wide)).apply {
                nextVideo = { SharedVideoOutput(output, dispatchQueue("test.analysis")) }
            }
            val provider = IosCameraProvider(
                system,
                queue = { it() },
                main = { it() },
                library = null,
                newCapture = { control, view ->
                    IosCameraCapture(
                        FakePhotoOutput(), control::recordingOutputs, view, hasMicrophone = false,
                        io = MediaIo(temporaryDirectory = folder))
                },
                // A test binary has no app whose interface UIKit could read.
                interfaceOrientation = object : InterfaceOrientation {
                    override val value = INTERFACE_PORTRAIT

                    override fun follow() = AutoCloseable {}
                },
            ).also { it.watch() }
            val session = CameraSession(provider, scope, io = MediaIo(temporaryDirectory = folder))
            try {
                assertIs<CameraSessionState.Open>(session.open(provider.cameras.value.first().id))
                CameraTest(scope, folder, made).test(session, output)
                val movies = FileSystem.SYSTEM.list(folder).filter { it.name.endsWith(".mov") }
                assertEquals(1, movies.size)
                for (movie in movies) {
                    val size = videoTrackOf(movie.toString()).naturalSize.useContents { width to height }
                    assertTrue(size.first > 0 && size.second > 0, "$movie plays")
                }
            } finally {
                session.close()
                streaming.cancel()
                scope.cancel()
                FileSystem.SYSTEM.deleteRecursively(folder)
            }
        }

    /** The video track of the movie at [path]. */
    private fun videoTrackOf(path: String): AVAssetTrack {
        val asset = AVURLAsset(NSURL.fileURLWithPath(path), null)
        var tracks: List<AVAssetTrack> = emptyList()
        val done = dispatch_semaphore_create(0)
        asset.loadTracksWithMediaType(AVMediaTypeVideo!!) { loaded, _ ->
            tracks = loaded.orEmpty().filterIsInstance<AVAssetTrack>()
            dispatch_semaphore_signal(done)
        }
        dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER)
        return tracks.single()
    }

    private companion object {
        /** The frames' width. */
        const val WIDTH = 320

        /** The frames' height. */
        const val HEIGHT = 240

        /** UIInterfaceOrientationPortrait. */
        const val INTERFACE_PORTRAIT = 1L

        /** How long each recording runs. */
        const val RECORD_MILLIS = 1_000L
    }
}
