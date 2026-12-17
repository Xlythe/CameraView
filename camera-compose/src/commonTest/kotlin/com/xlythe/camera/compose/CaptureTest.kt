package com.xlythe.camera.compose

import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.FRONT
import com.xlythe.camera.compose.FakeCameraProvider.Companion.PHONE_CAPABILITIES
import com.xlythe.camera.compose.MediaFixtures.JPEG
import com.xlythe.camera.compose.MediaFixtures.MP4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class CaptureTest {
    private val files = FileSystem.SYSTEM

    /** A folder of the test's own, for the files it names. */
    private val folder: Path = newFolder()

    /** A folder of the test's own, for the temporary files the library makes. */
    private val temporary: Path = newFolder()

    private val library = FakeMediaLibrary()

    @AfterTest
    fun deleteFolders() {
        files.deleteRecursively(folder)
        files.deleteRecursively(temporary)
    }

    private fun newFolder(): Path =
        (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "camera-compose-test-${Random.nextLong().toULong()}")
            .also { FileSystem.SYSTEM.createDirectories(it, mustCreate = true) }

    /**
     * A session whose recordings count time on the test's clock and whose files are written on
     * the test's dispatcher, so every step happens when the test lets it.
     */
    private fun TestScope.sessionOn(provider: FakeCameraProvider): CameraSession =
        CameraSession(
            provider, backgroundScope, timeSource = testScheduler.timeSource,
            io = MediaIo(
                temporaryDirectory = temporary, library = library,
                io = StandardTestDispatcher(testScheduler)),
        ).also { runCurrent() }

    /** Opens [camera] with [capture], able to do [capabilities]. */
    private fun TestScope.openWith(
        session: CameraSession,
        provider: FakeCameraProvider,
        capture: CameraCapture?,
        capabilities: CameraCapabilities = EVERYTHING,
        camera: CameraInfo = BACK,
    ): FakeOpenedCamera {
        val result = async { session.open(camera.id) }
        runCurrent()
        val opened = provider.opens.last().succeed(capabilities = capabilities, capture = capture)
        runCurrent()
        assertIs<CameraSessionState.Open>(result.getCompleted())
        return opened
    }

    /** What the open camera can do now. */
    private fun CameraSession.capabilities(): CameraCapabilities =
        assertIs<CameraSessionState.Open>(state.value).capabilities

    /** A file in the test's folder. */
    private fun file(name: String): MediaDestination.File =
        MediaDestination.File((folder / name).toString())

    private fun contentsOf(path: String): ByteArray = files.read(path.toPath()) { readByteArray() }

    /** The names of everything in [path], so a test sees what a write left behind. */
    private fun namesIn(path: Path): List<String> = files.list(path).map { it.name }.sorted()

    /** The failure [block] threw. */
    private suspend fun failureOf(block: suspend () -> Unit): CaptureFailure =
        assertFailsWith<CaptureException> { block() }.failure

    // Pictures

    @Test
    fun aPictureIsWrittenWholeToItsFileAndReturned() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val options = PictureOptions(flash = FlashMode.OFF, quality = CaptureQuality.MAX)

        val result = async { session.takePicture(file("picture.jpg"), options) }
        runCurrent()
        val picture = capture.pictures.single()
        assertSame(options, picture.options)
        assertFalse(files.exists(folder / "picture.jpg"), "nothing is at the path until it's whole")
        picture.succeed(orientation = MediaOrientation.TRANSPOSE)
        runCurrent()

        val media = result.getCompleted()
        assertEquals((folder / "picture.jpg").toString(), assertIs<MediaSource.File>(media.source).path)
        assertEquals(MimeType.JPEG, media.mimeType)
        assertEquals(MediaOrientation.TRANSPOSE, media.orientation)
        assertContentEquals(JPEG, contentsOf((folder / "picture.jpg").toString()))
        assertEquals(listOf("picture.jpg"), namesIn(folder))
        assertEquals(emptyList(), namesIn(temporary))
    }

    @Test
    fun aPictureGoesToEveryKindOfDestination() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val streamed = mutableListOf<ByteArray>()
        val destinations = listOf(
            MediaDestination.Memory,
            MediaDestination.Temporary,
            MediaDestination.Stream { streamed += it },
            MediaDestination.Library,
        )

        val media = destinations.map { destination ->
            val result = async { session.takePicture(destination, PictureOptions(FlashMode.OFF)) }
            runCurrent()
            capture.pictures.last().succeed()
            runCurrent()
            result.getCompleted()
        }

        assertContentEquals(JPEG, assertIs<MediaSource.Memory>(media[0].source).bytes)
        val temporaryFile = assertIs<MediaSource.File>(media[1].source).path
        assertContentEquals(JPEG, contentsOf(temporaryFile))
        assertContentEquals(JPEG, streamed.reduce { a, b -> a + b })
        assertNull(media[2].source)
        val item = assertIs<MediaSource.Library>(media[3].source).reference
        assertContentEquals(JPEG, library.items.getValue(item).second)
        media[1].close()
        assertFalse(files.exists(temporaryFile.toPath()), "closing deletes a temporary file")
        assertEquals(emptyList(), namesIn(temporary))
    }

    @Test
    fun withNoCameraOpenAPictureFailsAsClosed() = runTest {
        val session = sessionOn(FakeCameraProvider())

        assertEquals(CaptureFailure.CameraClosed, failureOf { session.takePicture(file("a.jpg")) })
        assertEquals(emptyList(), namesIn(folder))
    }

    @Test
    fun aCameraThatCannotTakePicturesSaysWhy() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)

        openWith(session, provider, capture = null)
        assertEquals(CaptureFailure.NotImplemented, failureOf { session.takePicture(file("a.jpg")) })

        val capture = FakeCapture()
        openWith(session, provider, capture, EVERYTHING.copy(photo = Capability.Unsupported))
        assertEquals(CaptureFailure.Unsupported, failureOf { session.takePicture(file("a.jpg")) })

        openWith(session, provider, capture, EVERYTHING.copy(photo = Capability.NotImplemented))
        assertEquals(CaptureFailure.NotImplemented, failureOf { session.takePicture(file("a.jpg")) })
        assertTrue(capture.pictures.isEmpty(), "the platform is never asked")
    }

    @Test
    fun aForcedFlashNeedsOneAndAutomaticFlashDoesNot() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, EVERYTHING.copy(flash = Capability.Unsupported), FRONT)

        assertEquals(
            CaptureFailure.Unsupported,
            failureOf { session.takePicture(file("on.jpg"), PictureOptions(FlashMode.ON)) })
        val auto = async { session.takePicture(file("auto.jpg"), PictureOptions(FlashMode.AUTO)) }
        runCurrent()
        capture.pictures.single().succeed()
        runCurrent()
        assertIs<MediaSource.File>(auto.getCompleted().source)
    }

    @Test
    fun whileTheCameraIsInterruptedAPictureIsUnavailable() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        provider.opens.last().callback.onInterrupted(InterruptionReason.BACKGROUND)
        runCurrent()

        assertEquals(
            CaptureFailure.Unavailable(UnavailableReason.Interrupted(InterruptionReason.BACKGROUND)),
            failureOf { session.takePicture(file("a.jpg")) })
        assertTrue(capture.pictures.isEmpty())
    }

    @Test
    fun picturesAreTakenOneAtATimeInTheOrderAsked() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)

        val results = (0..2).map { async { session.takePicture(file("$it.jpg")) } }
        runCurrent()
        for (index in 0..2) {
            assertEquals(index + 1, capture.pictures.size, "one at a time")
            assertTrue(capture.pictures[index].path.contains("$index.jpg"), "in the order asked")
            capture.pictures[index].succeed(byteArrayOf(index.toByte()))
            runCurrent()
            assertTrue(results[index].isCompleted)
        }
        for (index in 0..2) {
            assertContentEquals(byteArrayOf(index.toByte()), contentsOf((folder / "$index.jpg").toString()))
        }
    }

    @Test
    fun aPictureGivenUpWhileWaitingItsTurnIsNeverTaken() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)

        val first = async { session.takePicture(file("first.jpg")) }
        val second = async { session.takePicture(file("second.jpg")) }
        val third = async { session.takePicture(file("third.jpg")) }
        runCurrent()
        second.cancel()
        runCurrent()
        capture.pictures.single().succeed()
        runCurrent()

        assertEquals(2, capture.pictures.size)
        assertTrue(capture.pictures[1].path.contains("third.jpg"))
        capture.pictures[1].succeed()
        runCurrent()
        assertTrue(first.isCompleted && third.isCompleted)
        assertEquals(listOf("first.jpg", "third.jpg"), namesIn(folder))
    }

    @Test
    fun cancellingAPictureWhileItIsWrittenLeavesNothing() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)

        val result = async { session.takePicture(file("picture.jpg")) }
        runCurrent()
        val picture = capture.pictures.single()
        picture.writeHalf()
        assertEquals(1, namesIn(folder).size, "half a picture is written beside the path")
        result.cancel()
        runCurrent()

        assertTrue(picture.cancelled, "the platform hears it")
        assertEquals(emptyList(), namesIn(folder))

        // And the camera is free for the next one.
        val next = async { session.takePicture(file("next.jpg")) }
        runCurrent()
        capture.pictures.last().succeed()
        runCurrent()
        assertTrue(next.isCompleted)
    }

    @Test
    fun aPictureTheCameraFailsLeavesNothing() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)

        val result = async { runCatching { session.takePicture(file("picture.jpg")) } }
        runCurrent()
        capture.pictures.single().writeHalf()
        capture.pictures.single().fail(CaptureFailure.SystemError(3))
        runCurrent()

        val failure = assertIs<CaptureException>(result.getCompleted().exceptionOrNull())
        assertEquals(CaptureFailure.SystemError(3), failure.failure)
        assertEquals(emptyList(), namesIn(folder))
    }

    @Test
    fun aLibraryThePlatformDoesNotReachFailsTheWrite() = runTest {
        val provider = FakeCameraProvider()
        val session = CameraSession(
            provider, backgroundScope, timeSource = testScheduler.timeSource,
            io = MediaIo(temporaryDirectory = temporary, library = null,
                io = StandardTestDispatcher(testScheduler)))
        runCurrent()
        val capture = FakeCapture()
        openWith(session, provider, capture)

        assertEquals(
            CaptureFailure.WriteFailed(MediaFailure.NotImplemented),
            failureOf { session.takePicture(MediaDestination.Library) })
        assertTrue(capture.pictures.isEmpty())
    }

    @Test
    fun closingTheCameraFailsAPictureUnderWayAndLeavesNothing() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)

        val first = async { runCatching { session.takePicture(file("first.jpg")) } }
        val second = async { runCatching { session.takePicture(file("second.jpg")) } }
        runCurrent()
        capture.pictures.single().writeHalf()
        session.close()
        runCurrent()

        assertEquals(
            CaptureFailure.CameraClosed,
            assertIs<CaptureException>(first.getCompleted().exceptionOrNull()).failure)
        assertEquals(
            CaptureFailure.CameraClosed,
            assertIs<CaptureException>(second.getCompleted().exceptionOrNull()).failure)
        assertTrue(capture.pictures.single().cancelled)
        assertEquals(emptyList(), namesIn(folder))
    }

    @Test
    fun anInterruptionFailsAPictureUnderWay() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)

        val result = async { runCatching { session.takePicture(file("picture.jpg")) } }
        runCurrent()
        provider.opens.last().callback.onInterrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP)
        runCurrent()

        assertEquals(
            CaptureFailure.Unavailable(
                UnavailableReason.Interrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP)),
            assertIs<CaptureException>(result.getCompleted().exceptionOrNull()).failure)
        assertEquals(emptyList(), namesIn(folder))

        // Given back, the camera takes pictures again.
        provider.opens.last().callback.onInterruptionEnded()
        runCurrent()
        val next = async { session.takePicture(file("next.jpg")) }
        runCurrent()
        capture.pictures.last().succeed()
        runCurrent()
        assertTrue(next.isCompleted)
    }

    @Test
    fun theSessionEndingFailsAPictureUnderWay() = runTest {
        val provider = FakeCameraProvider()
        val sessionScope = CoroutineScope(backgroundScope.coroutineContext + Job())
        val session = CameraSession(
            provider, sessionScope, timeSource = testScheduler.timeSource,
            io = MediaIo(temporaryDirectory = temporary, library = library,
                io = StandardTestDispatcher(testScheduler)))
        runCurrent()
        val capture = FakeCapture()
        val camera = openWith(session, provider, capture)

        val result = async { runCatching { session.takePicture(file("picture.jpg")) } }
        runCurrent()
        sessionScope.cancel()
        runCurrent()

        assertEquals(
            CaptureFailure.CameraClosed,
            assertIs<CaptureException>(result.getCompleted().exceptionOrNull()).failure)
        assertEquals(1, camera.closes)
        assertEquals(CaptureFailure.CameraClosed, failureOf { session.takePicture(file("late.jpg")) })
    }

    // Recordings

    /**
     * A capture says where it was taken as camera-view tags it unless the app says otherwise: the
     * device's location, which each platform reads, nowhere, or a place the app gives, which
     * reaches the platform as given.
     */
    @Test
    fun aCaptureSaysWhereItWasTakenAsTheAppAsks() = runTest {
        assertEquals(CaptureLocation.Device, PictureOptions().location)
        assertEquals(CaptureLocation.Device, RecordingOptions().location)

        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val place = GeoLocation(
            -33.8568, 151.2153, altitude = 12.5, accuracy = 4f, speed = 1.5f, bearing = 270f,
            time = 1_765_700_000_000L)
        val given = CaptureLocation.Given(place)
        assertEquals(given, CaptureLocation.Given(GeoLocation(
            -33.8568, 151.2153, altitude = 12.5, accuracy = 4f, speed = 1.5f, bearing = 270f,
            time = 1_765_700_000_000L)))

        val taking = async {
            session.takePicture(file("there.jpg"), PictureOptions(FlashMode.OFF, location = given))
        }
        runCurrent()
        assertEquals(given, capture.pictures.single().options.location)
        capture.pictures.single().succeed()
        runCurrent()
        taking.await()

        val starting = async {
            session.startRecording(
                file("nowhere.mp4"), RecordingOptions(audio = false, location = CaptureLocation.None))
        }
        runCurrent()
        assertEquals(CaptureLocation.None, capture.recordings.single().options.location)
        capture.recordings.single().begin()
        runCurrent()
        starting.getCompleted().cancel()
        runCurrent()

        // A place off the globe, or a reading that can't be one, is the app's mistake.
        assertFailsWith<IllegalArgumentException> { GeoLocation(90.5, 0.0) }
        assertFailsWith<IllegalArgumentException> { GeoLocation(0.0, -180.5) }
        assertFailsWith<IllegalArgumentException> { GeoLocation(0.0, 0.0, altitude = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { GeoLocation(0.0, 0.0, accuracy = -1f) }
        assertFailsWith<IllegalArgumentException> { GeoLocation(0.0, 0.0, bearing = 360f) }
    }

    @Test
    fun aRecordingCountsItsTimeAndBytesAndStopsIntoItsFile() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val options = RecordingOptions(audio = true, maxDuration = 30.seconds, maxBytes = 1_000_000)

        val started = async { session.startRecording(file("video.mp4"), options) }
        runCurrent()
        val platform = capture.recordings.single()
        assertSame(options, platform.options)
        assertFalse(started.isCompleted, "returns once the camera records")
        platform.begin()
        runCurrent()
        val recording = started.getCompleted()
        assertEquals(RecordingState.RECORDING, recording.state.value)

        platform.record(MP4.copyOf(1000))
        advanceTimeBy(1500.milliseconds)
        runCurrent()
        assertEquals(RecordingProgress(1500.milliseconds, 1000), recording.progress.value)

        platform.record(MP4.copyOfRange(1000, MP4.size))
        val stopped = async { recording.stop() }
        runCurrent()
        val media = stopped.getCompleted()
        assertEquals(1, platform.stops)
        assertEquals(RecordingState.ENDED, recording.state.value)
        assertEquals(RecordingProgress(1500.milliseconds, MP4.size.toLong()), recording.progress.value)
        assertEquals(MimeType.MP4, media.mimeType)
        assertContentEquals(MP4, contentsOf((folder / "video.mp4").toString()))
        assertEquals(listOf("video.mp4"), namesIn(folder))
        assertSame(media, recording.await())

        // The time counted stops with the recording.
        advanceTimeBy(5.seconds)
        assertEquals(1500.milliseconds, recording.progress.value.duration)
    }

    @Test
    fun stoppingTwiceReturnsTheSameVideoAndStopsTheCameraOnce() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val recording = record(session, capture, file("video.mp4"))
        val platform = capture.recordings.single()
        platform.finishesOnStop = false

        val first = async { recording.stop() }
        val second = async { recording.stop() }
        runCurrent()
        assertEquals(RecordingState.STOPPING, recording.state.value)
        platform.finish()
        runCurrent()

        assertSame(first.getCompleted(), second.getCompleted())
        assertSame(first.getCompleted(), recording.stop())
        assertEquals(1, platform.stops)
    }

    @Test
    fun pausesAreNotCountedOrRecorded() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val recording = record(session, capture, file("video.mp4"))
        val platform = capture.recordings.single()

        advanceTimeBy(1.seconds)
        recording.pause()
        recording.pause()
        assertEquals(RecordingState.PAUSED, recording.state.value)
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(1.seconds, recording.progress.value.duration)
        recording.resume()
        recording.resume()
        assertEquals(RecordingState.RECORDING, recording.state.value)
        advanceTimeBy(1.seconds)
        recording.stop()

        assertEquals(2.seconds, recording.progress.value.duration)
        assertEquals(1, platform.pauses)
        assertEquals(1, platform.resumes)
    }

    @Test
    fun aCameraThatCannotPauseSaysSoAndKeepsRecording() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, EVERYTHING.copy(pause = Capability.Unsupported))
        val recording = record(session, capture, file("video.mp4"))

        assertEquals(CaptureFailure.Unsupported, failureOf { recording.pause() })
        assertEquals(RecordingState.RECORDING, recording.state.value)
        assertEquals(0, capture.recordings.single().pauses)
        recording.stop()

        // One that says it can and then won't fails the same way, and records on.
        openWith(session, provider, capture, EVERYTHING)
        val next = record(session, capture, file("next.mp4"))
        capture.recordings.last().refusesPause = true
        assertEquals(CaptureFailure.Unsupported, failureOf { next.pause() })
        assertEquals(RecordingState.RECORDING, next.state.value)
        next.stop()
        assertEquals(listOf("next.mp4", "video.mp4"), namesIn(folder))
    }

    @Test
    fun aLimitEndsTheRecordingByItself() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val recording =
            record(session, capture, file("video.mp4"), RecordingOptions(maxDuration = 2.seconds))
        val platform = capture.recordings.single()
        assertEquals(2.seconds, platform.options.maxDuration)

        advanceTimeBy(2.seconds)
        platform.record(MP4)
        platform.finish()
        runCurrent()

        assertEquals(RecordingState.ENDED, recording.state.value)
        val media = recording.await()
        assertContentEquals(MP4, contentsOf((folder / "video.mp4").toString()))
        assertSame(media, recording.stop())
        assertEquals(0, platform.stops, "nothing left to stop")
        recording.pause()
        recording.resume()
        assertEquals(0, platform.pauses + platform.resumes, "an ended recording takes no commands")
    }

    @Test
    fun aCancelledRecordingKeepsNothing() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val recording = record(session, capture, file("video.mp4"))
        val platform = capture.recordings.single()
        platform.record(MP4)

        recording.cancel()
        runCurrent()

        assertTrue(platform.cancelled)
        assertEquals(RecordingState.ENDED, recording.state.value)
        assertEquals(CaptureFailure.Cancelled, failureOf { recording.await() })
        assertEquals(CaptureFailure.Cancelled, failureOf { recording.stop() })
        assertEquals(emptyList(), namesIn(folder))

        // The camera records again.
        record(session, capture, file("next.mp4")).stop()
        assertEquals(listOf("next.mp4"), namesIn(folder))
    }

    @Test
    fun theCameraIsFreeAsSoonAsACallerHearsARecordingEnded() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val stopped = record(session, capture, file("stopped.mp4"))
        capture.recordings.last().record(MP4)

        // A caller resumed at once, as one on another thread may be, asks straight away.
        val afterStop = async(Dispatchers.Unconfined) {
            stopped.stop()
            session.startRecording(file("cancelled.mp4"))
        }
        runCurrent()
        capture.recordings.last().begin()
        runCurrent()
        val cancelled = afterStop.getCompleted()
        capture.recordings.last().record(MP4)

        val afterCancel = async(Dispatchers.Unconfined) {
            cancelled.cancel()
            runCatching { cancelled.await() }
            session.startRecording(file("last.mp4"))
        }
        runCurrent()
        capture.recordings.last().begin()
        runCurrent()
        val last = afterCancel.getCompleted()
        assertEquals(RecordingState.RECORDING, last.state.value)
        capture.recordings.last().record(MP4)
        val ended = async { last.stop() }
        runCurrent()
        ended.getCompleted()
        assertEquals(listOf("last.mp4", "stopped.mp4"), namesIn(folder).sorted())
    }

    @Test
    fun cancellingTheCallerBeforeTheRecordingStartsKeepsNothing() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)

        val started = async { session.startRecording(file("video.mp4")) }
        runCurrent()
        capture.recordings.single().record(MP4.copyOf(10))
        started.cancel()
        runCurrent()

        assertTrue(capture.recordings.single().cancelled)
        assertEquals(emptyList(), namesIn(folder))
    }

    @Test
    fun aRecordingThatFailsSaysWhyAndKeepsNothing() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)

        val refused = async { runCatching { session.startRecording(file("a.mp4")) } }
        runCurrent()
        capture.recordings.single().failToStart(CaptureFailure.SystemError(100))
        runCurrent()
        assertEquals(
            CaptureFailure.SystemError(100),
            assertIs<CaptureException>(refused.getCompleted().exceptionOrNull()).failure)

        val recording = record(session, capture, file("b.mp4"))
        capture.recordings.last().record(MP4.copyOf(100))
        capture.recordings.last().fail(CaptureFailure.WriteFailed(MediaFailure.StorageFull))
        runCurrent()
        assertEquals(CaptureFailure.WriteFailed(MediaFailure.StorageFull), failureOf { recording.await() })
        assertEquals(emptyList(), namesIn(folder))
    }

    @Test
    fun soundNeedsTheMicrophoneButAVideoWithoutItDoesNot() = runTest {
        val provider = FakeCameraProvider(microphone = PermissionStatus.DENIED)
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)

        assertEquals(
            CaptureFailure.Unavailable(
                UnavailableReason.PermissionRequired(Permission.MICROPHONE, PermissionStatus.DENIED)),
            failureOf { session.startRecording(file("sound.mp4"), RecordingOptions(audio = true)) })
        assertTrue(capture.recordings.isEmpty(), "the platform is never asked")

        val silent = record(session, capture, file("silent.mp4"), RecordingOptions(audio = false))
        assertFalse(capture.recordings.single().options.audio)
        silent.stop()

        provider.permissions.getValue(Permission.MICROPHONE).value = PermissionStatus.GRANTED
        runCurrent()
        record(session, capture, file("sound.mp4"), RecordingOptions(audio = true)).stop()
        assertEquals(listOf("silent.mp4", "sound.mp4"), namesIn(folder))
    }

    @Test
    fun aCameraWithoutAMicrophoneRecordsOnlyWithoutSound() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, EVERYTHING.copy(audio = Capability.Unsupported))

        assertEquals(
            CaptureFailure.Unsupported,
            failureOf { session.startRecording(file("sound.mp4")) })
        record(session, capture, file("silent.mp4"), RecordingOptions(audio = false)).stop()
    }

    @Test
    fun oneRecordingRunsAtATime() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val recording = record(session, capture, file("first.mp4"))

        assertEquals(CaptureFailure.Busy, failureOf { session.startRecording(file("second.mp4")) })
        assertEquals(
            CaptureFailure.Busy,
            failureOf { session.takeBurst(3, { file("burst-$it.jpg") }).toList() })
        assertEquals(1, capture.recordings.size)

        recording.stop()
        record(session, capture, file("second.mp4")).stop()
        assertEquals(listOf("first.mp4", "second.mp4"), namesIn(folder))
    }

    @Test
    fun aPictureDuringARecordingIsTakenWhereTheCameraCanTakeOneBeside() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val recording = record(session, capture, file("video.mp4"))

        val picture = async { session.takePicture(file("snapshot.jpg")) }
        runCurrent()
        capture.pictures.single().succeed()
        runCurrent()
        assertTrue(picture.isCompleted)
        assertEquals(RecordingState.RECORDING, recording.state.value)
        recording.stop()

        openWith(session, provider, capture, EVERYTHING.copy(snapshot = Capability.Unsupported))
        val next = record(session, capture, file("next.mp4"))
        assertEquals(CaptureFailure.Unsupported, failureOf { session.takePicture(file("no.jpg")) })
        assertEquals(RecordingState.RECORDING, next.state.value, "the recording carries on")
        assertEquals(1, capture.pictures.size)

        // Once the recording ends, a picture needs nothing beside it.
        next.stop()
        val after = async { session.takePicture(file("after.jpg")) }
        runCurrent()
        capture.pictures.last().succeed()
        runCurrent()
        assertTrue(after.isCompleted)
    }

    @Test
    fun aRecordingStartsOnceThePictureAskedBeforeItIsTaken() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, EVERYTHING.copy(snapshot = Capability.Unsupported))

        val picture = async { session.takePicture(file("picture.jpg")) }
        val started = async { session.startRecording(file("video.mp4")) }
        runCurrent()
        assertTrue(capture.recordings.isEmpty(), "the recording waits for the picture")
        capture.pictures.single().succeed()
        runCurrent()
        assertTrue(picture.isCompleted)

        capture.recordings.single().begin()
        runCurrent()
        started.getCompleted().stop()
        assertEquals(listOf("picture.jpg", "video.mp4"), namesIn(folder))
    }

    @Test
    fun anInterruptionEndsARecordingAndKeepsIt() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val recording = record(session, capture, file("video.mp4"))
        capture.recordings.single().record(MP4)

        provider.opens.last().callback.onInterrupted(InterruptionReason.BACKGROUND)
        runCurrent()

        assertEquals(1, capture.recordings.single().stops)
        assertEquals(RecordingState.ENDED, recording.state.value)
        assertContentEquals(
            MP4, contentsOf(assertIs<MediaSource.File>(recording.await().source).path))
    }

    @Test
    fun closingTheCameraEndsARecordingAndKeepsIt() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        val camera = openWith(session, provider, capture)
        val recording = record(session, capture, file("video.mp4"))
        val platform = capture.recordings.single()
        platform.finishesOnStop = false
        platform.record(MP4)

        session.close()
        runCurrent()
        assertEquals(1, platform.stops, "asked to end before its camera closes")
        assertEquals(1, camera.closes)
        assertEquals(RecordingState.STOPPING, recording.state.value)

        // A camera finishes the file once it has closed.
        platform.finish()
        runCurrent()
        assertContentEquals(MP4, contentsOf((folder / "video.mp4").toString()))
        assertIs<MediaSource.File>(recording.await().source)
    }

    @Test
    fun aRecordingOutlivesTheSessionLongEnoughToFinish() = runTest {
        val provider = FakeCameraProvider()
        val sessionScope = CoroutineScope(backgroundScope.coroutineContext + Job())
        val session = CameraSession(
            provider, sessionScope, timeSource = testScheduler.timeSource,
            io = MediaIo(temporaryDirectory = temporary, library = library,
                io = StandardTestDispatcher(testScheduler)))
        runCurrent()
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val recording = record(session, capture, file("video.mp4"))
        capture.recordings.single().record(MP4)

        sessionScope.cancel()
        runCurrent()

        assertEquals(1, capture.recordings.single().stops)
        assertContentEquals(MP4, contentsOf((folder / "video.mp4").toString()))
        assertIs<MediaSource.File>(recording.await().source)
    }

    // Bursts

    @Test
    fun aBurstWritesEachPictureWhereItsIndexSaysInOrder() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val options = PictureOptions(FlashMode.OFF)

        val taken = async { session.takeBurst(3, { file("burst-$it.jpg") }, options).toList() }
        runCurrent()
        val burst = capture.bursts.single()
        assertEquals(3, burst.count)
        assertSame(options, burst.options)
        repeat(3) { burst.take(byteArrayOf(it.toByte())) }
        burst.end()
        runCurrent()

        val media = taken.getCompleted()
        assertEquals(3, media.size)
        media.forEachIndexed { index, picture ->
            assertEquals(MediaOrientation.ROTATE_90, picture.orientation)
            assertContentEquals(
                byteArrayOf(index.toByte()), contentsOf(assertIs<MediaSource.File>(picture.source).path))
        }
        assertEquals(listOf("burst-0.jpg", "burst-1.jpg", "burst-2.jpg"), namesIn(folder))
        assertFalse(files.exists(burst.directory.toPath()), "the camera's own files are deleted")
    }

    @Test
    fun aBurstEndsEarlyWhenItsCollectorStopsAndKeepsWhatItEmitted() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)

        val taken = async {
            session.takeBurst(10, { file("burst-$it.jpg") }, PictureOptions(FlashMode.OFF))
                .take(2).toList()
        }
        runCurrent()
        val burst = capture.bursts.single()
        repeat(3) { burst.take() }
        runCurrent()

        assertEquals(2, taken.getCompleted().size)
        assertTrue(burst.cancelled)
        assertFalse(files.exists(burst.directory.toPath()))
        assertTrue(namesIn(folder).containsAll(listOf("burst-0.jpg", "burst-1.jpg")))

        // The camera takes pictures again.
        val next = async { session.takePicture(file("next.jpg")) }
        runCurrent()
        capture.pictures.single().succeed()
        runCurrent()
        assertTrue(next.isCompleted)
    }

    @Test
    fun aPictureOrRecordingDuringABurstIsBusy() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)

        val taken = async { session.takeBurst(5, { file("burst-$it.jpg") }).toList() }
        runCurrent()
        assertEquals(CaptureFailure.Busy, failureOf { session.takePicture(file("picture.jpg")) })
        assertEquals(CaptureFailure.Busy, failureOf { session.startRecording(file("video.mp4")) })
        assertEquals(
            CaptureFailure.Busy, failureOf { session.takeBurst(2, { file("again-$it.jpg") }).toList() })
        capture.bursts.single().end()
        runCurrent()
        assertEquals(emptyList(), taken.getCompleted())
    }

    @Test
    fun aBurstTheCameraCannotTakeSaysWhy() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, EVERYTHING.copy(burst = Capability.NotImplemented))

        assertEquals(
            CaptureFailure.NotImplemented,
            failureOf { session.takeBurst(3, { file("burst-$it.jpg") }).toList() })
        assertFailsWith<IllegalArgumentException> { session.takeBurst(0, { file("none.jpg") }) }
        assertTrue(capture.bursts.isEmpty())
    }

    @Test
    fun anInterruptionFailsABurstAndKeepsWhatItEmitted() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture)
        val emitted = mutableListOf<Media>()

        val taken = async {
            runCatching {
                session.takeBurst(5, { file("burst-$it.jpg") }).collect { emitted += it }
            }
        }
        runCurrent()
        capture.bursts.single().take()
        runCurrent()
        provider.opens.last().callback.onInterrupted(InterruptionReason.SYSTEM_PRESSURE)
        runCurrent()

        assertEquals(
            CaptureFailure.Unavailable(
                UnavailableReason.Interrupted(InterruptionReason.SYSTEM_PRESSURE)),
            assertIs<CaptureException>(taken.getCompleted().exceptionOrNull()).failure)
        assertEquals(1, emitted.size)
        assertEquals(listOf("burst-0.jpg"), namesIn(folder))
    }

    /** Starts a recording into [destination] and lets the fake start it. */
    private fun TestScope.record(
        session: CameraSession,
        capture: FakeCapture,
        destination: MediaDestination,
        options: RecordingOptions = RecordingOptions(),
    ): Recording {
        val started = async { session.startRecording(destination, options) }
        runCurrent()
        capture.recordings.last().begin()
        runCurrent()
        return started.getCompleted()
    }

    // Video modes

    @Test
    fun aRecordingIsTakenInTheVideoModesSet() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        val opening = async { session.open(BACK.id) }
        runCurrent()
        provider.opens.last()
            .succeed(capabilities = VIDEO_MODES, capture = capture, control = FakeCameraControl())
        runCurrent()
        assertIs<CameraSessionState.Open>(opening.getCompleted())
        session.setVideoFrameRate(24)
        session.setDynamicRange(DynamicRange.HDR)

        record(session, capture, file("a.mp4")).stop()
        runCurrent()

        assertEquals(VideoMode(24, null, DynamicRange.HDR), capture.modes.single())
    }

    @Test
    fun aSlowMotionRecordingNeedsNoMicrophoneAndRulesOutAPictureBesideIt() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, VIDEO_MODES.copy(audio = Capability.Unsupported))
        session.setSlowMotionFrameRate(240)

        record(session, capture, file("a.mp4"))
        val picture = assertFailsWith<CaptureException> { session.takePicture(file("b.jpg")) }

        assertEquals(VideoMode(null, 240), capture.modes.single())
        assertEquals(8.0, capture.modes.single().slowdown)
        assertEquals(CaptureFailure.Unavailable(UnavailableReason.Combination), picture.failure)
        assertEquals(
            ControlFailure.Unavailable(UnavailableReason.Combination),
            assertFailsWith<ControlException> { session.setDynamicRange(DynamicRange.SDR) }.failure)
    }

    @Test
    fun slowMotionThatBecameUnavailableRefusesTheRecording() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, VIDEO_MODES)
        session.setSlowMotionFrameRate(120)
        provider.opens.last().callback.onCapabilitiesChanged(
            VIDEO_MODES.copy(slowMotionFrameRates = Capability.Unavailable(UnavailableReason.Combination)))
        runCurrent()

        val refused = assertFailsWith<CaptureException> { session.startRecording(file("a.mp4")) }

        assertEquals(CaptureFailure.Unavailable(UnavailableReason.Combination), refused.failure)
        assertTrue(capture.recordings.isEmpty())
    }

    // Exposure brackets

    @Test
    fun aBracketTakesEachStepHeldToTheCamerasRangeAsJpegs() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, EVERY_FORMAT.copy(exposureBracket = BRACKET_RANGE))
        session.setPictureFormat(PictureFormat.PNG)
        val options = PictureOptions(FlashMode.OFF)

        val taken = async {
            session.takeExposureBracket(listOf(-3f, 0f, 1.5f), { file("bracket-$it.jpg") }, options)
                .toList()
        }
        runCurrent()
        val bracket = capture.brackets.single()
        assertEquals(listOf(-2f, 0f, 1.5f), bracket.steps)
        assertEquals(0f, bracket.compensation)
        assertSame(options, bracket.pictures.options)
        repeat(3) { bracket.pictures.take(byteArrayOf(it.toByte())) }
        bracket.pictures.end()
        runCurrent()

        val media = taken.getCompleted()
        assertEquals(listOf(MimeType.JPEG, MimeType.JPEG, MimeType.JPEG), media.map { it.mimeType })
        media.forEachIndexed { index, picture ->
            assertContentEquals(
                byteArrayOf(index.toByte()), contentsOf(assertIs<MediaSource.File>(picture.source).path))
        }
        assertEquals(listOf("bracket-0.jpg", "bracket-1.jpg", "bracket-2.jpg"), namesIn(folder))
        assertFalse(files.exists(bracket.pictures.directory.toPath()), "the camera's own files are deleted")
        assertEquals(PictureFormat.PNG, session.controls.value.pictureFormat)
    }

    @Test
    fun aBracketIsTakenAloneAndWithoutTheFlash() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, EVERYTHING.copy(exposureBracket = BRACKET_RANGE))

        assertEquals(
            CaptureFailure.Unsupported,
            failureOf {
                session.takeExposureBracket(
                    listOf(0f), { file("lit-$it.jpg") }, PictureOptions(FlashMode.ON)).toList()
            })
        val taken = async {
            session.takeExposureBracket(listOf(-1f, 1f), { file("bracket-$it.jpg") }).toList()
        }
        runCurrent()
        assertEquals(CaptureFailure.Busy, failureOf { session.takePicture(file("picture.jpg")) })
        assertEquals(
            CaptureFailure.Busy, failureOf { session.takeBurst(2, { file("burst-$it.jpg") }).toList() })
        assertEquals(
            CaptureFailure.Busy,
            failureOf { session.takeExposureBracket(listOf(0f), { file("again-$it.jpg") }).toList() })
        capture.brackets.single().pictures.end()
        runCurrent()
        assertEquals(emptyList(), taken.getCompleted())
        assertTrue(capture.pictures.isEmpty())
    }

    @Test
    fun aBracketTheCameraCannotTakeSaysWhy() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, EVERYTHING)

        assertEquals(
            CaptureFailure.NotImplemented,
            failureOf { session.takeExposureBracket(listOf(0f), { file("bracket-$it.jpg") }).toList() })
        assertFailsWith<IllegalArgumentException> {
            session.takeExposureBracket(emptyList(), { file("none.jpg") })
        }
        assertFailsWith<IllegalArgumentException> {
            session.takeExposureBracket(listOf(Float.NaN), { file("none.jpg") })
        }
        assertTrue(capture.brackets.isEmpty())
    }

    // Picture formats

    @Test
    fun aPictureAndABurstAreWrittenInTheFormatSet() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        // No platform controls: the format is the session's own.
        openWith(session, provider, capture, EVERY_FORMAT)

        session.setPictureFormat(PictureFormat.PNG)
        assertEquals(PictureFormat.PNG, session.controls.value.pictureFormat)
        val result = async { session.takePicture(file("picture.png"), PictureOptions(FlashMode.OFF)) }
        runCurrent()
        val picture = capture.pictures.single()
        assertEquals(PictureFormat.PNG, picture.format)
        picture.succeed()
        runCurrent()
        assertEquals(MimeType.PNG, result.getCompleted().mimeType)

        session.setPictureFormat(PictureFormat.HEIF)
        val taken = async { session.takeBurst(2, { file("burst-$it.heic") }, PictureOptions(FlashMode.OFF)).toList() }
        runCurrent()
        val burst = capture.bursts.single()
        assertEquals(PictureFormat.HEIF, burst.format)
        repeat(2) { burst.take() }
        burst.end()
        runCurrent()
        assertEquals(listOf(MimeType.HEIC, MimeType.HEIC), taken.getCompleted().map { it.mimeType })
    }

    @Test
    fun aFormatTheCameraCantWriteIsRefusedAndEachOpenStartsInJpeg() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        openWith(session, provider, FakeCapture(), EVERYTHING)
        assertEquals(
            ControlFailure.NotImplemented,
            assertFailsWith<ControlException> { session.setPictureFormat(PictureFormat.RAW) }.failure)
        openWith(
            session, provider, FakeCapture(),
            EVERY_FORMAT.copy(pictureFormats = EVERY_FORMAT.pictureFormats + (PictureFormat.RAW to Capability.Unsupported)))
        assertEquals(
            ControlFailure.Unsupported,
            assertFailsWith<ControlException> { session.setPictureFormat(PictureFormat.RAW) }.failure)
        session.setPictureFormat(PictureFormat.ULTRA_HDR)
        assertEquals(PictureFormat.ULTRA_HDR, session.controls.value.pictureFormat)

        openWith(session, provider, FakeCapture(), EVERY_FORMAT, camera = FRONT)
        assertEquals(PictureFormat.JPEG, session.controls.value.pictureFormat)
    }

    @Test
    fun theCamerasOwnFormatsRuleOutBurstsAndSnapshots() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, EVERY_FORMAT)
        val unavailable = Capability.Unavailable(UnavailableReason.Combination)

        for (format in listOf(PictureFormat.RAW, PictureFormat.ULTRA_HDR)) {
            session.setPictureFormat(format)
            val capabilities = assertIs<CameraSessionState.Open>(session.state.value).capabilities
            assertEquals(unavailable, capabilities.burst)
            assertEquals(unavailable, capabilities.snapshot)
            assertEquals(
                CaptureFailure.Unavailable(UnavailableReason.Combination),
                failureOf { session.takeBurst(2, { file("burst-$it.dng") }).toList() })
        }
        session.setPictureFormat(PictureFormat.JPEG)
        val capabilities = assertIs<CameraSessionState.Open>(session.state.value).capabilities
        assertEquals(Capability.Supported(Unit), capabilities.burst)
        assertEquals(Capability.Supported(Unit), capabilities.snapshot)
        assertTrue(capture.bursts.isEmpty())
    }

    @Test
    fun aLookRulesOutTheCamerasOwnFormats() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        openWith(session, provider, capture, EVERY_FORMAT)
        session.setPictureFormat(PictureFormat.RAW)
        val unavailable = Capability.Unavailable(UnavailableReason.Combination)

        session.setLook(Look(intensity = 0.5f))
        runCurrent()
        val formats = assertIs<CameraSessionState.Open>(session.state.value).capabilities.pictureFormats
        assertEquals(unavailable, formats[PictureFormat.RAW])
        assertEquals(unavailable, formats[PictureFormat.ULTRA_HDR])
        assertEquals(Capability.Supported(Unit), formats[PictureFormat.HEIF])
        assertEquals(Capability.Supported(Unit), formats[PictureFormat.PNG])
        // The format stays set, and a picture in it fails until the look is gone.
        assertEquals(
            CaptureFailure.Unavailable(UnavailableReason.Combination),
            failureOf { session.takePicture(file("picture.dng")) })
        assertTrue(capture.pictures.isEmpty())

        session.setLook(null)
        runCurrent()
        val result = async { session.takePicture(file("picture.dng"), PictureOptions(FlashMode.OFF)) }
        runCurrent()
        assertEquals(PictureFormat.RAW, capture.pictures.single().format)
        capture.pictures.single().succeed()
        runCurrent()
        assertEquals(MimeType.DNG, result.getCompleted().mimeType)
    }

    // Motion photos

    /**
     * Motion photos are the camera's to keep: turned on through its controls, they rule out
     * bursts, snapshots and every format but JPEG; a format, look or photo mode that rules them
     * out refuses them, and one set while they're on fails the next picture until it's gone.
     */
    @Test
    fun motionPhotosAreJpegsTakenOneAtATime() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        val control = FakeCameraControl()
        val opening = async { session.open(BACK.id) }
        runCurrent()
        provider.opens.last().succeed(
            capabilities = EVERY_FORMAT.copy(
                motionPhoto = Capability.Supported(Unit),
                photoModes = PhotoMode.entries.associateWith { Capability.Supported(Unit) },
                look = Capability.Supported(Unit)),
            capture = capture,
            control = control)
        runCurrent()
        assertIs<CameraSessionState.Open>(opening.getCompleted())
        val unavailable = Capability.Unavailable(UnavailableReason.Combination)
        val refused = ControlFailure.Unavailable(UnavailableReason.Combination)

        session.setPictureFormat(PictureFormat.HEIF)
        assertEquals(unavailable, session.capabilities().motionPhoto)
        assertEquals(refused, assertFailsWith<ControlException> { session.setMotionPhoto(true) }.failure)
        session.setPictureFormat(PictureFormat.JPEG)

        session.setMotionPhoto(true)
        assertEquals("motion photo true", control.calls.last())
        assertTrue(session.controls.value.motionPhoto)
        val on = session.capabilities()
        assertEquals(unavailable, on.burst)
        assertEquals(unavailable, on.snapshot)
        assertEquals(unavailable, on.pictureFormats[PictureFormat.HEIF])
        assertEquals(Capability.Supported(Unit), on.pictureFormats[PictureFormat.JPEG])
        val taken = async { session.takePicture(file("motion.jpg"), PictureOptions(FlashMode.OFF)) }
        runCurrent()
        capture.pictures.single().also { assertEquals(PictureFormat.JPEG, it.format) }.succeed()
        runCurrent()
        assertEquals(MimeType.JPEG, taken.getCompleted().mimeType)

        session.setLook(Look(intensity = 0.5f))
        runCurrent()
        assertEquals(unavailable, session.capabilities().motionPhoto)
        assertEquals(
            CaptureFailure.Unavailable(UnavailableReason.Combination),
            failureOf { session.takePicture(file("drawn.jpg")) })
        session.setLook(null)
        runCurrent()

        session.setPhotoMode(PhotoMode.NIGHT)
        assertEquals(unavailable, session.capabilities().motionPhoto)
        session.setPhotoMode(null)
        session.setMotionPhoto(false)
        assertEquals("motion photo false", control.calls.last())
        assertEquals(Capability.Supported(Unit), session.capabilities().burst)
    }

    @Test
    fun aCameraWithoutMotionPhotosSaysWhy() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        openWith(session, provider, FakeCapture(), EVERYTHING)

        assertEquals(Capability.NotImplemented, session.capabilities().motionPhoto)
        assertEquals(
            ControlFailure.NotImplemented,
            assertFailsWith<ControlException> { session.setMotionPhoto(true) }.failure)
    }

    /** A bracket is several pictures, so motion photos, taken one at a time, rule it out. */
    @Test
    fun motionPhotosRuleOutExposureBrackets() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        val opening = async { session.open(BACK.id) }
        runCurrent()
        provider.opens.last().succeed(
            capabilities = EVERYTHING.copy(
                motionPhoto = Capability.Supported(Unit), exposureBracket = BRACKET_RANGE),
            capture = capture,
            control = FakeCameraControl())
        runCurrent()
        assertIs<CameraSessionState.Open>(opening.getCompleted())

        session.setMotionPhoto(true)
        assertEquals(
            Capability.Unavailable(UnavailableReason.Combination),
            session.capabilities().exposureBracket)
        assertEquals(
            CaptureFailure.Unavailable(UnavailableReason.Combination),
            failureOf { session.takeExposureBracket(listOf(-1f, 1f), { file("motion-$it.jpg") }).toList() })
        assertTrue(capture.brackets.isEmpty())

        session.setMotionPhoto(false)
        assertEquals(BRACKET_RANGE, session.capabilities().exposureBracket)
        val taken = async {
            session.takeExposureBracket(listOf(-1f, 1f), { file("bracket-$it.jpg") }).toList()
        }
        runCurrent()
        capture.brackets.single().pictures.end()
        runCurrent()
        assertEquals(emptyList(), taken.getCompleted())
    }

    @Test
    fun aPhotoModeWritesJpegsAndTheFormatSetComesBackAfterIt() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val capture = FakeCapture()
        val opening = async { session.open(BACK.id) }
        runCurrent()
        // The camera runs the mode itself, as Android's does.
        provider.opens.last().succeed(
            capabilities = EVERY_FORMAT.copy(
                photoModes = PhotoMode.entries.associateWith { Capability.Supported(Unit) }),
            capture = capture,
            control = FakeCameraControl())
        runCurrent()
        assertIs<CameraSessionState.Open>(opening.getCompleted())
        session.setPictureFormat(PictureFormat.HEIF)
        val unavailable = Capability.Unavailable(UnavailableReason.Combination)

        session.setPhotoMode(PhotoMode.NIGHT)
        val formats = assertIs<CameraSessionState.Open>(session.state.value).capabilities.pictureFormats
        assertEquals(Capability.Supported(Unit), formats[PictureFormat.JPEG])
        for (format in PictureFormat.entries - PictureFormat.JPEG) assertEquals(unavailable, formats[format])
        assertEquals(
            ControlFailure.Unavailable(UnavailableReason.Combination),
            assertFailsWith<ControlException> { session.setPictureFormat(PictureFormat.PNG) }.failure)
        val inMode = async { session.takePicture(file("night.jpg"), PictureOptions(FlashMode.OFF)) }
        runCurrent()
        assertEquals(PictureFormat.JPEG, capture.pictures.single().format)
        capture.pictures.single().succeed()
        runCurrent()
        assertEquals(MimeType.JPEG, inMode.getCompleted().mimeType)

        session.setPhotoMode(null)
        assertEquals(PictureFormat.HEIF, session.controls.value.pictureFormat)
        val after = async { session.takePicture(file("after.heic"), PictureOptions(FlashMode.OFF)) }
        runCurrent()
        assertEquals(PictureFormat.HEIF, capture.pictures.last().format)
        capture.pictures.last().succeed()
        runCurrent()
        assertEquals(MimeType.HEIC, after.getCompleted().mimeType)
    }

    private companion object {
        /** A camera that can do everything the session asks of one. */
        /** Exposure brackets of up to two stops either way, in any step. */
        val BRACKET_RANGE = Capability.Supported(SupportedRange(-2f..2f, 0f))

        val EVERYTHING = PHONE_CAPABILITIES.copy(
            snapshot = Capability.Supported(Unit),
            pause = Capability.Supported(Unit),
            burst = Capability.Supported(Unit),
            flash = Capability.Supported(Unit),
        )

        /** [EVERYTHING], with HDR, steady rates and slow motion. */
        val VIDEO_MODES = EVERYTHING.copy(
            dynamicRanges = DynamicRange.entries.associateWith { Capability.Supported(Unit) },
            videoFrameRates = Capability.Supported(listOf(24, 30)),
            slowMotionFrameRates = Capability.Supported(listOf(120, 240)),
        )

        /** [EVERYTHING], in every picture format. */
        val EVERY_FORMAT = EVERYTHING.copy(
            pictureFormats = PictureFormat.entries.associateWith { Capability.Supported(Unit) },
        )
    }
}
