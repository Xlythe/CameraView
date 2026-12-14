package com.xlythe.camera.compose

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * An open camera of one platform's, on the shared session, for [CaptureContract] to capture with.
 * The platform's test makes it from its own cameras: camera-view's on Android, synthetic frames
 * through AVFoundation's writer on iOS, GStreamer's test patterns on the desktop.
 */
internal interface CaptureScene {
    /** The session, with the camera open. */
    val session: CameraSession

    /** What the open camera can do. */
    val capabilities: CameraCapabilities

    /** A path for a new file called [name], in a folder of the test's own. */
    fun file(name: String): String

    /** Lets the camera stream for [millis] milliseconds, as a capture records it. */
    suspend fun stream(millis: Long)
}

/**
 * What every platform's captures do through the shared session, the same on each: a test per
 * platform runs these on its own cameras, with Android's camera-view as the reference. Each
 * capture is checked as a file an app would get, never through the platform's own types.
 */
abstract class CaptureContract {
    /** Opens a camera on this platform's session, runs [test] on it, and closes everything. */
    internal abstract fun withCamera(test: suspend CaptureScene.() -> Unit)

    /** A picture is a whole file of the platform's picture type, where the app said. */
    @Test
    fun aPictureIsAWholeFileWhereTheAppSays() = withCamera {
        assertIs<Capability.Supported<Unit>>(capabilities.photo)
        val path = file("picture.jpg")
        val media = session.takePicture(MediaDestination.File(path))
        assertEquals(MimeType.JPEG, media.mimeType)
        assertEquals(path, assertIs<MediaSource.File>(media.source).path)
        val bytes = read(path)
        assertTrue(bytes.size > 4, "${bytes.size} bytes")
        assertEquals(0xFF, bytes[0].toInt() and 0xFF, "a JPEG's start")
        assertEquals(0xD8, bytes[1].toInt() and 0xFF, "a JPEG's start")
        assertEquals(0xD9, bytes.last().toInt() and 0xFF, "a JPEG's end")
    }

    /** A picture given up before it's written leaves nothing behind. */
    @Test
    fun aPictureGivenUpLeavesNothing() = withCamera {
        val path = file("given-up.jpg")
        coroutineScope {
            val taking = async(start = CoroutineStart.UNDISPATCHED) {
                session.takePicture(MediaDestination.File(path))
            }
            taking.cancel()
            runCatching { taking.await() }
        }
        stream(SETTLE_MILLIS)
        assertFalse(exists(path), "a file at $path")
    }

    /** A burst writes each of its pictures, each a whole file. */
    @Test
    fun aBurstWritesEachPicture() = withCamera {
        if (capabilities.burst !is Capability.Supported) return@withCamera
        val pictures = session.takeBurst(3, { MediaDestination.File(file("burst-$it.jpg")) })
            .toList()
        assertEquals(3, pictures.size)
        val paths = pictures.map { assertIs<MediaSource.File>(it.source).path }
        assertEquals(3, paths.toSet().size, "three files: $paths")
        paths.forEach { path -> assertEquals(0xD9, read(path).last().toInt() and 0xFF, path) }
    }

    /** A recording is a whole movie file of the platform's video type once it's stopped. */
    @Test
    fun aRecordingIsAWholeMovieOnceStopped() = withCamera {
        assertIs<Capability.Supported<Unit>>(capabilities.video)
        val path = file("recording.video")
        val recording = session.startRecording(
            MediaDestination.File(path), RecordingOptions(audio = false))
        assertEquals(RecordingState.RECORDING, recording.state.value)
        stream(RECORD_MILLIS)
        val media = recording.stop()
        assertEquals(RecordingState.ENDED, recording.state.value)
        assertTrue(media.mimeType == MimeType.MP4 || media.mimeType == MimeType.QUICKTIME)
        assertMovie(path)
    }

    /** A recording with sound is a whole movie too, where the camera records sound. */
    @Test
    fun aRecordingWithSoundIsAWholeMovie() = withCamera {
        if (capabilities.audio !is Capability.Supported) return@withCamera
        val path = file("sound.video")
        val recording = session.startRecording(
            MediaDestination.File(path), RecordingOptions(audio = true))
        stream(RECORD_MILLIS)
        recording.stop()
        assertMovie(path)
    }

    /** A paused recording records again once resumed, into the same file. */
    @Test
    fun aPausedRecordingResumesIntoTheSameFile() = withCamera {
        if (capabilities.pause !is Capability.Supported) return@withCamera
        val path = file("paused.video")
        val recording = session.startRecording(
            MediaDestination.File(path), RecordingOptions(audio = false))
        stream(RECORD_MILLIS / 2)
        recording.pause()
        assertEquals(RecordingState.PAUSED, recording.state.value)
        stream(RECORD_MILLIS / 2)
        recording.resume()
        assertEquals(RecordingState.RECORDING, recording.state.value)
        stream(RECORD_MILLIS / 2)
        recording.stop()
        assertMovie(path)
    }

    /** A cancelled recording leaves nothing behind. */
    @Test
    fun aCancelledRecordingLeavesNothing() = withCamera {
        val path = file("cancelled.video")
        val recording = session.startRecording(
            MediaDestination.File(path), RecordingOptions(audio = false))
        stream(RECORD_MILLIS / 2)
        recording.cancel()
        assertEquals(
            CaptureFailure.Cancelled, assertFailsWith<CaptureException> { recording.await() }.failure)
        stream(SETTLE_MILLIS)
        assertFalse(exists(path), "a file at $path")
    }

    /** A recording ends by itself at its limit, keeping what it recorded. */
    @Test
    fun aRecordingEndsByItselfAtItsLimit() = withCamera {
        val path = file("limited.video")
        val recording = session.startRecording(
            MediaDestination.File(path),
            RecordingOptions(audio = false, maxDuration = 1.seconds))
        val media = coroutineScope {
            val ended = async { recording.await() }
            withTimeout(LIMIT_TIMEOUT) {
                while (!ended.isCompleted) stream(STEP_MILLIS)
            }
            ended.await()
        }
        assertEquals(path, assertIs<MediaSource.File>(media.source).path)
        assertEquals(RecordingState.ENDED, recording.state.first())
        assertMovie(path)
    }

    private companion object {
        /** How long a recording records before it's stopped. */
        const val RECORD_MILLIS = 1_500L

        /** How long a capture given up has to leave nothing. */
        const val SETTLE_MILLIS = 500L

        /** How long each step of streaming is while a test waits for a recording to end. */
        const val STEP_MILLIS = 100L

        /** How long a limited recording may take to end by itself. */
        val LIMIT_TIMEOUT = 10.seconds

        /** Whether there's a file at [path]. */
        fun exists(path: String): Boolean = FileSystem.SYSTEM.exists(path.toPath())

        /** The bytes of the file at [path]. */
        fun read(path: String): ByteArray = FileSystem.SYSTEM.read(path.toPath()) { readByteArray() }

        /** Says the file at [path] is a whole ISO movie, MP4 or QuickTime, that says its type. */
        fun assertMovie(path: String) {
            val bytes = read(path)
            assertTrue(bytes.size > 1_000, "${bytes.size} bytes at $path")
            assertEquals("ftyp", bytes.copyOfRange(4, 8).decodeToString(), "a movie's first box")
            assertTrue(bytes.contains("moov"), "a movie's index at $path")
        }

        /** Whether these bytes hold [text], as ASCII. */
        fun ByteArray.contains(text: String): Boolean {
            val needle = text.encodeToByteArray()
            return (0..size - needle.size).any { start ->
                needle.indices.all { this[start + it] == needle[it] }
            }
        }
    }
}
