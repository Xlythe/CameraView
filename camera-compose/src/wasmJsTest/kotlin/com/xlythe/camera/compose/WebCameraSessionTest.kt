package com.xlythe.camera.compose

import androidx.compose.ui.unit.IntSize
import com.xlythe.camera.compose.web.WebCameraProvider
import com.xlythe.camera.compose.web.WebVideoPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The browser's cameras through the shared API, in a browser Karma starts with a fake camera and
 * microphone it grants without asking: listing, asking, opening, pictures and recordings.
 */
class WebCameraSessionTest {
    /** The permission is granted by asking, and the cameras are named once it is. */
    @Test
    fun askingGrantsTheCameraAndNamesTheCameras() = onPage { session ->
        assertEquals(PermissionStatus.GRANTED, session.requestPermission(Permission.CAMERA))
        val cameras = session.cameras.first { list -> list.isNotEmpty() && list.all { it.name != null } }
        assertTrue(cameras.all { it.lenses.isNotEmpty() })
    }

    /** A camera opens at the size it streams, and can take pictures and record. */
    @Test
    fun aCameraOpens() = onPage { session ->
        val open = opened(session)
        assertTrue(open.format.resolution.width > 0 && open.format.resolution.height > 0)
        assertIs<Capability.Supported<Unit>>(open.capabilities.photo)
        assertIs<Capability.Supported<Unit>>(open.capabilities.video)
        assertEquals(Capability.Unsupported, open.capabilities.pictureFormats[PictureFormat.RAW])
    }

    /** A picture is a JPEG of the whole frame, upright, where no viewfinder crops it. */
    @Test
    fun aPictureIsAJpegOfTheFrame() = onPage { session ->
        val open = opened(session)
        val media = session.takePicture(MediaDestination.Memory, PictureOptions(quality = CaptureQuality.MAX))
        val bytes = assertIs<MediaSource.Memory>(media.source).bytes
        assertEquals(MimeType.JPEG, media.mimeType)
        assertEquals(MediaOrientation.NORMAL, media.orientation)
        assertContentEquals(byteArrayOf(-1, -40), bytes.copyOf(2))
        val picture = WebPictures.decodePicture(bytes, MimeType.JPEG)
        assertEquals(open.format.resolution.width, picture.width)
        assertEquals(open.format.resolution.height, picture.height)
    }

    /** A PNG is a PNG, and a lower quality has fewer lines. */
    @Test
    fun aPngAtLowQualityHasItsLines() = onPage { session ->
        val open = opened(session)
        session.setPictureFormat(PictureFormat.PNG)
        val media = session.takePicture(MediaDestination.Memory, PictureOptions(quality = CaptureQuality.LOW))
        val bytes = assertIs<MediaSource.Memory>(media.source).bytes
        assertEquals(MimeType.PNG, media.mimeType)
        val picture = WebPictures.decodePicture(bytes, MimeType.PNG)
        val shorter = minOf(open.format.resolution.width, open.format.resolution.height)
        assertEquals(minOf(shorter, 480), minOf(picture.width, picture.height))
    }

    /**
     * A recording with a pause in it is a file the browser plays, of the frame's size, as long
     * as it recorded and no longer: the pause is left out.
     */
    @Test
    fun aRecordingPausesAndPlays() = onPage { session ->
        val open = opened(session)
        val recording = session.startRecording(
            MediaDestination.Temporary, RecordingOptions(audio = false, quality = CaptureQuality.MAX))
        delay(1500.milliseconds)
        recording.pause()
        assertEquals(RecordingState.PAUSED, recording.state.value)
        delay(1500.milliseconds)
        recording.resume()
        delay(1000.milliseconds)
        val media = recording.stop()
        media.use {
            val path = assertIs<MediaSource.File>(media.source).path
            val bytes = platformFileSystem.read(path.toPath()) { readByteArray() }
            assertTrue(bytes.size > 1000, "${bytes.size} bytes")
            assertTrue(isWebm(bytes) || isMp4(bytes), "a WebM or MP4 file: ${bytes.copyOf(12).toList()}")
            assertEquals(if (isMp4(bytes)) MimeType.MP4 else MimeType("video/webm"), media.mimeType)
            val ready = played(path)
            assertEquals(IntSize(open.format.resolution.width, open.format.resolution.height), ready.size)
            // 2.5 s recorded, the 1.5 s pause left out, give or take a part of the file.
            assertTrue(ready.duration in 1.8.seconds..3.4.seconds, "lasts ${ready.duration}")
        }
    }

    /** A recording with sound records once the microphone is granted. */
    @Test
    fun aRecordingTakesSound() = onPage { session ->
        assertEquals(PermissionStatus.GRANTED, session.requestPermission(Permission.MICROPHONE))
        val open = opened(session)
        assertIs<Capability.Supported<Unit>>(open.capabilities.audio)
        val recording = session.startRecording(MediaDestination.Memory, RecordingOptions(audio = true))
        delay(1000.milliseconds)
        val media = recording.stop()
        assertTrue(assertIs<MediaSource.Memory>(media.source).bytes.size > 1000)
    }

    /** A cancelled recording leaves no file. */
    @Test
    fun aCancelledRecordingLeavesNoFile() = onPage { session ->
        opened(session)
        val before = platformFileSystem.list(platformTemporaryDirectory).toSet()
        val recording = session.startRecording(MediaDestination.Temporary, RecordingOptions(audio = false))
        delay(1000.milliseconds)
        recording.cancel()
        assertFailsWith<CaptureException> { recording.await() }
        assertEquals(before, platformFileSystem.list(platformTemporaryDirectory).toSet())
    }

    /** Each camera opens in turn, as switching between them does. */
    @Test
    fun eachCameraOpensInTurn() = onPage { session ->
        session.requestPermission(Permission.CAMERA)
        val cameras = session.cameras.first { list -> list.isNotEmpty() && list.all { it.name != null } }
        for (camera in cameras + cameras.first()) {
            assertIs<CameraSessionState.Open>(session.open(camera.id), "${camera.name}")
            assertIs<MediaSource.Memory>(session.takePicture(MediaDestination.Memory).source)
        }
    }

    /** Opens the first camera, asking for it first. */
    private suspend fun opened(session: CameraSession): CameraSessionState.Open {
        assertEquals(PermissionStatus.GRANTED, session.requestPermission(Permission.CAMERA))
        val camera = session.cameras.first { list -> list.isNotEmpty() && list.all { it.name != null } }.first()
        return assertIs<CameraSessionState.Open>(session.open(camera.id))
    }

    /** What the browser says of the video at [path] once it's ready to play. */
    private suspend fun played(path: String): VideoEvent.Ready {
        val ready = CompletableDeferred<VideoEvent>()
        val player = WebVideoPlayer(path) { event -> if (event !is VideoEvent.Playing) ready.complete(event) }
        try {
            return assertIs<VideoEvent.Ready>(withTimeout(10.seconds) { ready.await() })
        } finally {
            player.close()
        }
    }

    /** Runs [test] on a session of the browser's cameras, on the page's own clock. */
    private fun onPage(test: suspend (CameraSession) -> Unit) = runTest(timeout = 90.seconds) {
        withContext(Dispatchers.Default) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val provider = WebCameraProvider(scope)
            val session = CameraSession(provider, scope, PermissionPrompt { provider.request(it) })
            try {
                test(session)
            } finally {
                session.close()
                scope.cancel()
            }
        }
    }

    private companion object {
        /** Whether [bytes] start as a WebM file does, with EBML's header. */
        fun isWebm(bytes: ByteArray) = bytes.size > 4 &&
            bytes.copyOf(4).contentEquals(byteArrayOf(0x1A, 0x45, -33, -93))

        /** Whether [bytes] start as an MP4 file does, with its ftyp box. */
        fun isMp4(bytes: ByteArray) = bytes.size > 8 && bytes.copyOfRange(4, 8).decodeToString() == "ftyp"
    }
}
