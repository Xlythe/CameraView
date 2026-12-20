package com.xlythe.camera.compose

import com.xlythe.camera.compose.web.WebCameraProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A browser camera's photo modes and panoramas, through the shared session, as the desktop's
 * session tests take them: on a canvas camera, so a panorama sees the view turn.
 */
class WebModesTest {
    /**
     * Night, HDR and auto each take one picture of an ordinary picture's size, which says in EXIF
     * that it was processed, and night's that it's a night scene; while a mode is on, the camera
     * records nothing.
     */
    @Test
    fun eachMergingPhotoModeTakesOneProcessedPicture() = withCamera(CanvasPattern.BALL) { session, open, folder ->
        for (mode in listOf(PhotoMode.NIGHT, PhotoMode.HDR, PhotoMode.AUTO)) {
            assertEquals(Capability.Supported(Unit), open.capabilities.photoModes[mode], "$mode")
        }
        val ordinary = "$folder/ordinary.jpg"
        session.takePicture(MediaDestination.File(ordinary))
        val size = assertNotNull(ExifBlock.jpegSize(read(ordinary)))
        for (mode in listOf(PhotoMode.NIGHT, PhotoMode.HDR, PhotoMode.AUTO)) {
            session.setPhotoMode(mode)
            val now = assertIs<CameraSessionState.Open>(session.state.value).capabilities
            assertEquals(Capability.Unavailable(UnavailableReason.Combination), now.video)
            val path = "$folder/mode-$mode.jpg"
            val media = session.takePicture(MediaDestination.File(path))
            assertEquals(MimeType.JPEG, media.mimeType)
            val bytes = read(path)
            assertEquals(size, ExifBlock.jpegSize(bytes), "$mode's picture is an ordinary picture's size")
            val exif = assertNotNull(ExifBlock.fromPicture(bytes), "EXIF in $mode's picture")
            assertEquals(1L, exif.number(exif.exif, ExifBlock.TAG_CUSTOM_RENDERED), "$mode says it's processed")
            val scene = exif.number(exif.exif, ExifBlock.TAG_SCENE_CAPTURE_TYPE)
            assertEquals(if (mode == PhotoMode.NIGHT) 3L else null, scene, "$mode's scene")
            println("web-modes $mode ${bytes.size} bytes ${size.first}x${size.second}")
        }
        session.setPhotoMode(null)
        val after = assertIs<CameraSessionState.Open>(session.state.value).capabilities
        assertEquals(open.capabilities.video, after.video)
    }

    /**
     * A panorama of a pattern that scrolls as a turning camera's view does reports its progress,
     * takes in more than one frame's width, and writes an upright JPEG with its place; a
     * cancelled one writes nothing.
     */
    @Test
    fun aPanoramaFollowsAScrollingPattern() = withCamera(CanvasPattern.SCROLL) { session, open, folder ->
        assertEquals(Capability.Supported(Unit), open.capabilities.panorama)
        val gone = "$folder/gone.jpg"
        val cancelled = session.startPanorama(MediaDestination.File(gone))
        cancelled.cancel()
        assertFailsWith<CaptureException> { cancelled.await() }
        assertTrue(!platformFileSystem.exists(gone.toPath()), "nothing at $gone")

        val path = "$folder/panorama.jpg"
        val place = CaptureLocation.Given(GeoLocation(48.8584, 2.2945))
        val panorama = session.startPanorama(MediaDestination.File(path), PictureOptions(location = place))
        val swept = withTimeout(30_000) { panorama.progress.first { it.sweep >= 0.1f } }
        val media = panorama.finish()
        assertEquals(MediaOrientation.NORMAL, media.orientation)
        val bytes = read(path)
        val (width, height) = assertNotNull(ExifBlock.jpegSize(bytes), "a JPEG")
        println("web-modes panorama ${width}x$height after $swept")
        // A tenth of a whole turn past the first frame, as the desktop's test takes it.
        assertTrue(width > FRAME_WIDTH * 1.2, "${width}x$height")
        assertTrue(height > FRAME_HEIGHT * 0.85, "${width}x$height")
        val exif = assertNotNull(ExifBlock.fromPicture(bytes))
        assertTrue(exif.gps.isNotEmpty(), "the place it was taken")
    }

    /** Opens the first camera, showing [pattern], and runs [test] on it with a folder of its own. */
    private fun withCamera(
        pattern: CanvasPattern,
        test: suspend (CameraSession, CameraSessionState.Open, String) -> Unit,
    ): TestResult = runTest(timeout = 120.seconds) {
        withContext(Dispatchers.Default) {
            val camera = canvasCamera(pattern, FRAME_WIDTH, FRAME_HEIGHT)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val provider = WebCameraProvider(scope)
            val session = CameraSession(provider, scope, PermissionPrompt { provider.request(it) })
            val folder = "/web-modes-${++runs}"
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
        /** The canvas camera's width, as the desktop's test pattern's. */
        const val FRAME_WIDTH = 640

        /** The canvas camera's height. */
        const val FRAME_HEIGHT = 480

        /** How many cameras the tests have opened, so each has a folder of its own. */
        var runs = 0

        /** The bytes of the page's file at [path]. */
        fun read(path: String): ByteArray = platformFileSystem.read(path.toPath()) { readByteArray() }
    }
}
