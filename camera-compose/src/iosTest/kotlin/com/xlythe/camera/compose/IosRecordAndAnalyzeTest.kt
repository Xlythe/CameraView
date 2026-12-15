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
import platform.AVFoundation.AVAssetReader
import platform.AVFoundation.AVAssetReaderTrackOutput
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.loadTracksWithMediaType
import platform.AVFoundation.naturalSize
import platform.CoreFoundation.CFRelease
import platform.CoreMedia.CMSampleBufferGetPresentationTimeStamp
import platform.Foundation.NSThread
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

    /**
     * A slow analyzer, started and cancelled again and again while a recording runs, holds up
     * neither the recording nor the camera: the movie keeps every frame the camera made while it
     * recorded, the analyzer gets the newest frame after each call rather than a queue of old
     * ones, and a cancelled analysis is never called again.
     */
    @Test
    fun aSlowAnalyzerCancelledWhileRecordingStarvesNothing() = withCamera { session, output ->
        val path = file("slow-analysis.mov")
        val recording = session.startRecording(MediaDestination.File(path), RecordingOptions(audio = false))
        repeat(ROUNDS) { round ->
            val analysis = analyze(session) { NSThread.sleepForTimeInterval(SLOW_SECONDS) }
            analysis.awaitFrames(4)
            analysis.stop()
            val counted = analysis.count()
            delay((SLOW_SECONDS * 3 * 1000).toLong())
            assertEquals(counted, analysis.count(), "round $round: called after it was cancelled")
            // The newest frame after a call was made about a call later; a queued one, a frame later.
            val gaps = analysis.gapsMillis().drop(1)
            assertTrue(gaps.all { it >= SLOW_SECONDS * 1000 / 2 }, "round $round: gaps $gaps ms")
        }
        recording.stop()
        assertEquals(1, output.adds.size, "one output for both")
        assertEquals(0, output.refusals)
        // The camera makes a frame each 30th of a second, which the movie's times count in.
        val recorded = sampleTimesOf(path)
        val made = ((recorded.last() - recorded.first()) * 30 / 1_000_000_000L).toInt() + 1
        assertTrue(recorded.size >= made * 9 / 10, "${recorded.size} of $made frames recorded")
    }

    /**
     * Analyzes [session]'s frames until stopped, keeping each one's timestamp, and doing [work]
     * over each.
     */
    private fun CameraTest.analyze(session: CameraSession, work: () -> Unit = {}): Analysis {
        val seen = Stamps()
        val job = scope.launch {
            session.analyzeFrames(FrameOptions(format = FrameFormat.BGRA_8888)) { frame ->
                seen.add(frame.timestampNanos)
                work()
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

        /** The time between each frame analyzed and the next, in milliseconds. */
        fun gapsMillis(): List<Long> = seen.toList().zipWithNext { a, b -> (b - a) / 1_000_000 }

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

    /** The presentation times of the movie at [path]'s video samples, in nanoseconds, in order. */
    private fun sampleTimesOf(path: String): List<Long> {
        val asset = AVURLAsset(NSURL.fileURLWithPath(path), null)
        val reader = AVAssetReader.assetReaderWithAsset(asset, null)!!
        val output = AVAssetReaderTrackOutput.assetReaderTrackOutputWithTrack(videoTrackOf(asset), null)
        reader.addOutput(output)
        check(reader.startReading()) { "AVAssetReader can't read it: ${reader.error?.localizedDescription}" }
        val times = mutableListOf<Long>()
        while (true) {
            val buffer = output.copyNextSampleBuffer() ?: break
            times += CMSampleBufferGetPresentationTimeStamp(buffer).useContents {
                (value.toDouble() * 1_000_000_000L / timescale).toLong()
            }
            CFRelease(buffer)
        }
        return times.sorted()
    }

    /** The video track of the movie at [path]. */
    private fun videoTrackOf(path: String): AVAssetTrack =
        videoTrackOf(AVURLAsset(NSURL.fileURLWithPath(path), null))

    /** The video track of [asset]. */
    private fun videoTrackOf(asset: AVURLAsset): AVAssetTrack {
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

        /** How many times the slow analyzer is started and cancelled while one recording runs. */
        const val ROUNDS = 3

        /** How long the slow analyzer takes over each frame, in seconds. */
        const val SLOW_SECONDS = 0.3
    }
}
