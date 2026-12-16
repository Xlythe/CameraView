package com.xlythe.camera.compose

import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.photo.SyntheticPan
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path
import okio.SYSTEM
import kotlin.math.PI
import kotlin.math.tan
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A panorama through the session: it takes the camera's frames from analysis while it runs and
 * gives them back, stitches what came, writes it through the platform, and keeps to the rules
 * every capture does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PanoramaTest {
    /** Where the test's files go. */
    private val folder: Path =
        (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "camera-compose-pano-${Random.nextLong().toULong()}")
            .also { FileSystem.SYSTEM.createDirectories(it) }

    @AfterTest
    fun cleanUp() = FileSystem.SYSTEM.deleteRecursively(folder)

    /** What a phone that takes panoramas can do. */
    private val panoramas = FakeCameraProvider.PHONE_CAPABILITIES.copy(panorama = Capability.Supported(Unit))

    /** A file in the test's folder. */
    private fun file(name: String) = MediaDestination.File((folder / name).toString())

    /** A session that writes and processes on the test's thread. */
    private fun TestScope.sessionOn(provider: FakeCameraProvider): CameraSession =
        CameraSession(
            provider, backgroundScope,
            io = MediaIo(
                temporaryDirectory = folder, library = null, io = StandardTestDispatcher(testScheduler)),
            processor = StandardTestDispatcher(testScheduler),
        ).also { runCurrent() }

    /** Opens the back camera with [capture] and [frames], able to do [capabilities]. */
    private fun TestScope.open(
        session: CameraSession,
        provider: FakeCameraProvider,
        capture: FakeCapture,
        frames: FakeFrameSource,
        capabilities: CameraCapabilities = panoramas,
    ) {
        val result = async { session.open(BACK.id) }
        runCurrent()
        provider.opens.last().succeed(capabilities = capabilities, capture = capture, frames = frames)
        runCurrent()
        assertIs<CameraSessionState.Open>(result.getCompleted())
    }

    /** A synthetic turn's frames, a degree apart, 30 a second. */
    private fun frames(count: Int): List<CameraFrame> {
        val focal = 160 / tan(PI / 6)
        val pan = SyntheticPan(1000, 220, focal)
        return List(count) { i ->
            SyntheticPan.frame(
                pan.view(320, 180, (40.0 + i) * PI / 180, 0.0), 320, 180, nanos = i * 33_333_333L)
        }
    }

    @Test
    fun aPanoramaTakesTheFramesFromAnalysisAndGivesThemBack() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        val source = FakeFrameSource()
        val analyzed = mutableListOf<Long>()
        backgroundScope.launch { session.analyzeFrames { analyzed += it.timestampNanos } }
        open(session, provider, capture, source)
        val analysis = source.starts.single()

        val started = async {
            session.startPanorama(file("pano.jpg"), PictureOptions(location = CaptureLocation.None))
        }
        runCurrent()
        assertTrue(analysis.closed, "analysis gives the frames up")
        val pan = source.starts.last()
        assertEquals(FrameFormat.YUV_420, pan.options.format)
        val panorama = started.getCompleted()

        for (frame in frames(60)) pan.offer(frame)
        assertTrue(panorama.progress.value.sweep > 0f, "${panorama.progress.value}")
        val finished = async { panorama.finish() }
        runCurrent()
        val media = finished.getCompleted()
        assertEquals(MediaOrientation.NORMAL, media.orientation)
        assertEquals(MimeType.JPEG, media.mimeType)
        val (_, size, location) = capture.panoramas.single()
        assertTrue(FileSystem.SYSTEM.exists(folder / "pano.jpg"))
        assertTrue(size.first > 320, "$size")
        assertEquals(CaptureLocation.None, location)
        assertTrue(pan.closed)

        // Analysis gets the frames back.
        assertEquals(3, source.starts.size)
        source.starts.last().offer(7)
        assertEquals(listOf(7L), analyzed)
    }

    @Test
    fun aCancelledPanoramaWritesNothing() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        val source = FakeFrameSource()
        open(session, provider, capture, source)
        val started = async { session.startPanorama(file("pano.jpg")) }
        runCurrent()
        val panorama = started.getCompleted()
        for (frame in frames(10)) source.starts.last().offer(frame)
        panorama.cancel()
        runCurrent()
        val failure = assertFailsWith<CaptureException> { panorama.await() }
        assertEquals(CaptureFailure.Cancelled, failure.failure)
        assertTrue(capture.panoramas.isEmpty())
        assertTrue(source.starts.last().closed)
        // And the camera takes pictures again.
        val picture = async { session.takePicture(file("after.jpg")) }
        runCurrent()
        assertEquals(1, capture.pictures.size)
        picture.cancel()
    }

    @Test
    fun aPanoramaKeepsToTheRulesOfCaptures() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        val source = FakeFrameSource()
        open(session, provider, capture, source, FakeCameraProvider.PHONE_CAPABILITIES)
        // Not on a camera that can't.
        var failure = assertFailsWith<CaptureException> { session.startPanorama(file("a.jpg")) }
        assertEquals(CaptureFailure.NotImplemented, failure.failure)
        session.close()
        runCurrent()

        open(session, provider, capture, source)
        // Never with the flash.
        failure = assertFailsWith<CaptureException> {
            session.startPanorama(file("b.jpg"), PictureOptions(flash = FlashMode.ON))
        }
        assertEquals(CaptureFailure.Unsupported, failure.failure)
        val started = async { session.startPanorama(file("c.jpg")) }
        runCurrent()
        val panorama = started.getCompleted()
        // Nothing else beside it.
        failure = assertFailsWith<CaptureException> { session.takePicture(file("d.jpg")) }
        assertEquals(CaptureFailure.Busy, failure.failure)
        failure = assertFailsWith<CaptureException> { session.startPanorama(file("e.jpg")) }
        assertEquals(CaptureFailure.Busy, failure.failure)
        // Closing the camera ends it.
        session.close()
        runCurrent()
        failure = assertFailsWith<CaptureException> { panorama.await() }
        assertEquals(CaptureFailure.CameraClosed, failure.failure)
    }

    @Test
    fun aPhotoModeOrALookRulesItOut() {
        val combination = Capability.Unavailable(UnavailableReason.Combination)
        assertEquals(combination, panoramas.inPhotoMode().panorama)
        assertEquals(combination, panoramas.withPictureFormat(PictureFormat.JPEG, drawn = true).panorama)
        assertEquals(
            Capability.Supported(Unit), panoramas.withPictureFormat(PictureFormat.JPEG, drawn = false).panorama)
    }
}
