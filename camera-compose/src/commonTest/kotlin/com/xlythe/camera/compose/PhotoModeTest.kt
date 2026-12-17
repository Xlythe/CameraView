package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorMatrix
import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.PHONE_CAPABILITIES
import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.photo.Eyes
import com.xlythe.camera.compose.photo.FaceFinder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What [CameraSession.setPhotoMode] turns on, and the pictures a mode takes. */
@OptIn(ExperimentalCoroutinesApi::class)
class PhotoModeTest {
    private val files = FileSystem.SYSTEM

    /** A folder of the test's own, for the files it names. */
    private val folder: Path = newFolder()

    /** A folder of the test's own, for the temporary files the library makes. */
    private val temporary: Path = newFolder()

    @AfterTest
    fun deleteFolders() {
        files.deleteRecursively(folder)
        files.deleteRecursively(temporary)
    }

    private fun newFolder(): Path =
        (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "camera-compose-test-${Random.nextLong().toULong()}")
            .also { FileSystem.SYSTEM.createDirectories(it, mustCreate = true) }

    /** A session whose files are written and pictures processed on the test's dispatcher. */
    private fun TestScope.sessionOn(provider: FakeCameraProvider): CameraSession {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return CameraSession(
            provider, backgroundScope, timeSource = testScheduler.timeSource,
            io = MediaIo(temporaryDirectory = temporary, io = dispatcher),
            processor = dispatcher,
        ).also { runCurrent() }
    }

    /** Opens the back camera with these, able to do [capabilities]. */
    private fun TestScope.openWith(
        session: CameraSession,
        provider: FakeCameraProvider,
        control: CameraControl? = FakeCameraControl(),
        capture: CameraCapture? = null,
        processing: PictureProcessing? = null,
        frames: FrameSource? = null,
        capabilities: CameraCapabilities = WITH_MODES,
    ): FakeOpenedCamera {
        val result = async { session.open(BACK.id) }
        runCurrent()
        val opened = provider.opens.last().succeed(
            capabilities = capabilities, capture = capture, control = control, frames = frames,
            processing = processing)
        runCurrent()
        assertIs<CameraSessionState.Open>(result.getCompleted())
        return opened
    }

    private fun CameraSession.capabilities(): CameraCapabilities =
        assertIs<CameraSessionState.Open>(state.value).capabilities

    private suspend fun failureOf(block: suspend () -> Unit): ControlFailure =
        assertFailsWith<ControlException> { block() }.failure

    private fun file(name: String) = MediaDestination.File((folder / name).toString())

    @Test
    fun aModeComesOnAndRulesOutWhatItCannotRunBeside() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)

        session.setPhotoMode(PhotoMode.NIGHT)

        assertEquals("photo mode NIGHT", control.calls.last())
        assertEquals(PhotoMode.NIGHT, session.controls.value.photoMode)
        val inMode = session.capabilities()
        val combination = Capability.Unavailable(UnavailableReason.Combination)
        assertEquals(Capability.Supported(Unit), inMode.photo)
        assertEquals(combination, inMode.video)
        assertEquals(combination, inMode.snapshot)
        assertEquals(combination, inMode.pause)
        assertEquals(combination, inMode.burst)
        assertEquals(combination, inMode.flash)
        assertEquals(combination, inMode.torch)
        assertEquals(WITH_MODES.zoomRatio, inMode.zoomRatio)

        session.setPhotoMode(null)

        assertEquals("photo mode null", control.calls.last())
        assertNull(session.controls.value.photoMode)
        assertEquals(WITH_MODES, session.capabilities())
    }

    @Test
    fun retouchAndBlurAreTakenWhereFacesAndPeopleAreFound() {
        val supported = Capability.Supported(Unit)
        val missing = Capability.Unavailable(UnavailableReason.ModelMissing)

        val modes = processedPhotoModes(supported, supported, faces = supported, subjects = missing)
        assertEquals(supported, modes[PhotoMode.NIGHT])
        assertEquals(supported, modes[PhotoMode.FACE_RETOUCH])
        assertEquals(missing, modes[PhotoMode.BACKGROUND_BLUR])

        // A camera that takes no pictures takes them in no mode, whatever finds faces.
        val noPictures = processedPhotoModes(
            Capability.Unsupported, Capability.Unsupported, faces = supported, subjects = supported)
        assertEquals(PhotoMode.entries.associateWith { Capability.Unsupported }, noPictures)
    }

    @Test
    fun aModeTheCameraCannotTakeIsRefusedAndSaysWhy() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control, capabilities = WITH_MODES.copy(
            photoModes = WITH_MODES.photoModes + mapOf(
                PhotoMode.HDR to Capability.Unsupported,
                PhotoMode.BACKGROUND_BLUR to Capability.NotImplemented)))

        assertEquals(ControlFailure.Unsupported, failureOf { session.setPhotoMode(PhotoMode.HDR) })
        assertEquals(
            ControlFailure.NotImplemented, failureOf { session.setPhotoMode(PhotoMode.BACKGROUND_BLUR) })
        assertTrue(control.calls.none { it.startsWith("photo mode") })
        assertNull(session.controls.value.photoMode)
    }

    @Test
    fun aModeWaitsForNoRecordingButCanAlwaysBeTurnedOff() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture = capture)
        val started = async { session.startRecording(file("video.mp4"), RecordingOptions(audio = false)) }
        runCurrent()
        capture.recordings.last().begin()
        runCurrent()
        val recording = started.getCompleted()

        assertEquals(
            ControlFailure.Unavailable(UnavailableReason.Combination),
            failureOf { session.setPhotoMode(PhotoMode.NIGHT) })
        session.setPhotoMode(null)

        val stopped = async { recording.stop() }
        runCurrent()
        stopped.getCompleted().close()
        session.setPhotoMode(PhotoMode.NIGHT)
        assertEquals(PhotoMode.NIGHT, session.controls.value.photoMode)
        val refused = assertFailsWith<CaptureException> {
            session.startRecording(file("again.mp4"), RecordingOptions(audio = false))
        }
        assertEquals(CaptureFailure.Unavailable(UnavailableReason.Combination), refused.failure)
    }

    @Test
    fun aCameraWithNoControlsStillTakesTheModesTheSessionProcesses() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        openWith(session, provider, control = null, processing = FakeProcessing(grey = 60))

        session.setPhotoMode(PhotoMode.HDR)
        assertEquals(PhotoMode.HDR, session.controls.value.photoMode)
        assertEquals(ControlFailure.NotImplemented, failureOf { session.setZoomRatio(2f) })

        openWith(session, provider, control = null, processing = null)
        assertEquals(ControlFailure.NotImplemented, failureOf { session.setPhotoMode(PhotoMode.HDR) })
    }

    @Test
    fun aLitTorchIsPutOutAsAModeComesOn() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)
        session.setTorchEnabled(true)

        session.setPhotoMode(PhotoMode.HDR)

        assertEquals(listOf("torch true", "torch false", "photo mode HDR"), control.calls)
        assertEquals(false, session.controls.value.torchEnabled)
        assertEquals(
            ControlFailure.Unavailable(UnavailableReason.Combination),
            failureOf { session.setTorchEnabled(true) })
    }

    @Test
    fun aModeGivesTheExposureFocusAndWhiteBalanceBackToTheCamera() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control, capabilities = WITH_MODES.copy(
            iso = Capability.Supported(SupportedRange(32f..3200f, 1f)),
            exposureTime = Capability.Supported(SupportedRange(0.0001f..0.5f, 0f)),
            focusDistance = Capability.Supported(
                FocusDistances(SupportedRange(0f..10f, 0f), calibrated = true)),
            colorTemperature = Capability.Supported(SupportedRange(2000f..8000f, 1f))))
        session.setIso(100f)
        session.setFocusDistance(2f)
        session.setColorTemperature(5000f)
        session.setExposureCompensation(1f)
        control.calls.clear()

        session.setPhotoMode(PhotoMode.NIGHT)

        assertEquals(
            listOf(
                "manual exposure null null", "focus distance null", "white balance null",
                "exposure 0.0", "photo mode NIGHT"),
            control.calls)
        val controls = session.controls.value
        assertEquals(CameraControls(photoMode = PhotoMode.NIGHT), controls)
        val combination = Capability.Unavailable(UnavailableReason.Combination)
        val inMode = session.capabilities()
        assertEquals(combination, inMode.iso)
        assertEquals(combination, inMode.exposureTime)
        assertEquals(combination, inMode.focusDistance)
        assertEquals(combination, inMode.colorTemperature)
        assertEquals(combination, inMode.exposureCompensation)
        assertEquals(ControlFailure.Unavailable(UnavailableReason.Combination), failureOf { session.setIso(400f) })
        assertEquals(
            ControlFailure.Unavailable(UnavailableReason.Combination),
            failureOf { session.setExposureCompensation(1f) })

        session.setPhotoMode(null)

        assertEquals(Capability.Supported(SupportedRange(32f..3200f, 1f)), session.capabilities().iso)
        assertEquals(400f, session.setIso(400f))
    }

    @Test
    fun framesAreHandedOutForAnalysisOnlyWhileNoModeIsOn() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val frames = FrameSource { _, _ -> AutoCloseable {} }
        openWith(session, provider, frames = frames)
        assertEquals(frames, session.frameSource.value)

        session.setPhotoMode(PhotoMode.AUTO)
        assertNull(session.frameSource.value)

        session.setPhotoMode(null)
        assertEquals(frames, session.frameSource.value)
    }

    @Test
    fun theLookAndTheOverlaysAreDrawnOnlyWhileNoModeIsOn() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        openWith(session, provider, capabilities = WITH_MODES.copy(
            look = Capability.Supported(Unit), overlays = Capability.Supported(Unit),
            background = Capability.Supported(Unit)))
        val look = Look(ColorMatrix().apply { setToSaturation(0f) })
        val overlays = listOf(CameraOverlay(ImageStub(4, 2)))
        val background = CameraBackground.color(Color.Green)
        session.setLook(look)
        session.setOverlays(overlays)
        session.setBackground(background)
        runCurrent()

        session.setPhotoMode(PhotoMode.HDR)

        val combination = Capability.Unavailable(UnavailableReason.Combination)
        assertEquals(combination, session.capabilities().look)
        assertEquals(combination, session.capabilities().overlays)
        assertEquals(combination, session.capabilities().background)
        assertEquals(listOf(look, null), provider.looks)
        assertEquals(listOf(overlays, emptyList()), provider.overlays)
        assertEquals(listOf(background, null), provider.backgrounds)
        // Still set, for when the mode is off.
        assertEquals(look, session.look.value)
        assertEquals(overlays, session.overlays.value)
        assertEquals(background, session.background.value)

        session.setPhotoMode(null)

        assertEquals(Capability.Supported(Unit), session.capabilities().look)
        assertEquals(Capability.Supported(Unit), session.capabilities().background)
        assertEquals(listOf(look, null, look), provider.looks)
        assertEquals(listOf(overlays, emptyList(), overlays), provider.overlays)
        assertEquals(listOf(background, null, background), provider.backgrounds)

        // A camera opens with no mode on, so it draws them again.
        session.setPhotoMode(PhotoMode.NIGHT)
        openWith(session, provider)
        assertEquals(listOf(look, null, look, null, look), provider.looks)
    }

    @Test
    fun theInsetIsDrawnOnlyWhileNoModeIsOnAndOnlyWhenItChanges() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        openWith(session, provider)
        val inset = RecordingInset(CameraId("front"), Rect(0.6f, 0.6f, 0.95f, 0.9f))

        session.setRecordingInset(inset)
        session.setRecordingInset(inset)
        runCurrent()
        assertEquals(inset, session.recordingInset.value)
        assertEquals(listOf<RecordingInset?>(inset), provider.insets)

        session.setPhotoMode(PhotoMode.NIGHT)
        assertEquals(listOf(inset, null), provider.insets)
        // Still set, for when the mode is off.
        assertEquals(inset, session.recordingInset.value)

        session.setPhotoMode(null)
        session.setRecordingInset(null)
        runCurrent()
        assertEquals(listOf(inset, null, inset, null), provider.insets)
    }

    /**
     * A platform that streams a second camera only in a session made for both has the open camera
     * opened again, once, for the inset.
     */
    @Test
    fun anInsetThePlatformCanOnlyStreamAnewOpensTheCameraAgain() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        openWith(session, provider)
        provider.reopensForInset = true
        val opens = provider.opens.size

        session.setRecordingInset(RecordingInset(CameraId("front"), Rect(0.6f, 0.6f, 0.95f, 0.9f)))
        runCurrent()

        assertEquals(opens + 1, provider.opens.size)
        assertEquals(provider.opens[opens - 1].camera, provider.opens.last().camera)
    }

    @Test
    fun anInsetMustLieInsideTheFrame() {
        for (bounds in listOf(Rect(-0.1f, 0f, 0.5f, 0.5f), Rect(0.5f, 0.5f, 1.1f, 1f), Rect(0.5f, 0.5f, 0.5f, 0.9f))) {
            assertFailsWith<IllegalArgumentException>("$bounds") { RecordingInset(CameraId("front"), bounds) }
        }
    }

    @Test
    fun everyCameraOpensWithNoModeOn() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        openWith(session, provider)
        session.setPhotoMode(PhotoMode.NIGHT)

        openWith(session, provider)

        assertNull(session.controls.value.photoMode)
        assertEquals(WITH_MODES, session.capabilities())
    }

    @Test
    fun whereTheCameraRunsTheModeItsOwnPictureIsTaken() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture = capture, processing = null)
        session.setPhotoMode(PhotoMode.NIGHT)

        val result = async { session.takePicture(file("night.jpg")) }
        runCurrent()
        capture.pictures.single().succeed()
        runCurrent()

        assertNotNull(result.await())
        assertTrue(capture.bursts.isEmpty())
    }

    @Test
    fun aMergingModeMergesABurstTakenWithoutTheFlash() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        val processing = FakeProcessing(grey = 12)
        openWith(session, provider, capture = capture, processing = processing)
        session.setPhotoMode(PhotoMode.NIGHT)

        val result = async { session.takePicture(file("night.jpg"), PictureOptions(FlashMode.AUTO)) }
        runCurrent()
        val burst = capture.bursts.single()
        assertEquals(6, burst.count)
        assertEquals(FlashMode.OFF, burst.options.flash)
        val paths = (0 until 6).map { burst.take() }
        burst.end()
        runCurrent()

        val media = result.await()
        assertEquals(MimeType.JPEG, media.mimeType)
        val written = processing.written.single()
        assertEquals(PhotoMode.NIGHT, written.look)
        assertTrue(written.source in paths)
        assertTrue(written.brightest > 12, "Night brightened the burst")
        assertContentEquals(FakeProcessing.ENCODED, files.read((folder / "night.jpg")) { readByteArray() })
        // The burst's frames are gone with the folder they were taken into.
        assertTrue(paths.none { files.exists(it.toPath()) })
    }

    @Test
    fun aOnePictureModeWithNothingToWorkOnKeepsThePictureAsTaken() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        val processing = FakeProcessing(grey = 120)
        openWith(session, provider, capture = capture, processing = processing)
        session.setPhotoMode(PhotoMode.FACE_RETOUCH)

        val result = async { session.takePicture(file("face.jpg")) }
        runCurrent()
        capture.pictures.single().succeed(MediaFixtures.JPEG)
        runCurrent()

        assertNotNull(result.await())
        assertTrue(processing.written.isEmpty())
        assertContentEquals(MediaFixtures.JPEG, files.read((folder / "face.jpg")) { readByteArray() })
    }

    @Test
    fun aOnePictureModeProcessesThePictureItFindsAFaceIn() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        val processing = FakeProcessing(grey = 120) { upright ->
            listOf(Eyes(upright.width / 2f, upright.height / 3f, upright.width / 5f))
        }
        openWith(session, provider, capture = capture, processing = processing)
        session.setPhotoMode(PhotoMode.FACE_RETOUCH)

        val result = async { session.takePicture(file("face.jpg")) }
        runCurrent()
        capture.pictures.single().succeed()
        runCurrent()

        assertNotNull(result.await())
        assertEquals(PhotoMode.FACE_RETOUCH, processing.written.single().look)
        assertContentEquals(FakeProcessing.ENCODED, files.read((folder / "face.jpg")) { readByteArray() })
    }

    /**
     * Decodes every picture as a flat grey of [grey] with a little texture, faces found by
     * [faces], and writes [ENCODED] for every picture it's asked to, noting it.
     */
    private class FakeProcessing(
        /** The grey every picture decodes as. */
        private val grey: Int,
        /** Finds faces, where the test gives a way to. */
        faces: ((ArgbPicture) -> List<Eyes>)? = null,
    ) : PictureProcessing {
        /** A picture written. */
        class Written(val source: String, val look: PhotoMode?, val brightest: Int)

        /** Every picture written, in order. */
        val written = mutableListOf<Written>()

        override val faces: FaceFinder? = faces?.let { find -> FaceFinder { find(it) } }

        override suspend fun decode(path: String): DecodedPicture {
            assertTrue(FileSystem.SYSTEM.exists(path.toPath()), "$path was taken")
            val width = 96
            val height = 72
            return DecodedPicture(
                ArgbPicture(width, height, IntArray(width * height) { i ->
                    // Skin-toned where it's light enough, so a face has skin to smooth.
                    val v = (grey + (i % 7) * 2).coerceIn(0, 255)
                    (0xFF shl 24) or (v shl 16) or ((v * 3 / 4) shl 8) or (v * 3 / 5)
                }),
                MediaOrientation.NORMAL)
        }

        override suspend fun encode(picture: ArgbPicture, path: String, source: String, look: PhotoMode?) {
            written += Written(source, look, picture.pixels.maxOf { (it shr 16) and 0xFF })
            FileSystem.SYSTEM.write(path.toPath()) { write(ENCODED) }
        }

        companion object {
            /** What every processed picture's file holds. */
            val ENCODED = byteArrayOf(1, 2, 3, 4)
        }
    }

    private companion object {
        /** A phone's back camera with every mode and every control. */
        val WITH_MODES = PHONE_CAPABILITIES.copy(
            snapshot = Capability.Supported(Unit),
            pause = Capability.Supported(Unit),
            burst = Capability.Supported(Unit),
            flash = Capability.Supported(Unit),
            torch = Capability.Supported(Unit),
            photoModes = PhotoMode.entries.associateWith { Capability.Supported(Unit) },
        )
    }
}
