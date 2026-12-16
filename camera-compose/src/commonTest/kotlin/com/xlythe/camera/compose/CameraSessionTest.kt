package com.xlythe.camera.compose

import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.FRONT
import com.xlythe.camera.compose.FakeCameraProvider.Companion.PHONE_CAPABILITIES
import com.xlythe.camera.compose.FakeCameraProvider.Companion.WEBCAM
import com.xlythe.camera.compose.FakeCameraProvider.Companion.WEBCAM_CAPABILITIES
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CameraSessionTest {
    /** A session on [provider] that lives as long as the test, with its loop already running. */
    private fun TestScope.sessionOn(provider: FakeCameraProvider): CameraSession =
        CameraSession(provider, backgroundScope).also { runCurrent() }

    /** Opens [camera] and lets the fake open it, returning the camera the fake handed over. */
    private fun TestScope.openNow(
        session: CameraSession,
        provider: FakeCameraProvider,
        camera: CameraInfo,
        capabilities: CameraCapabilities = PHONE_CAPABILITIES,
    ): FakeOpenedCamera {
        val result = async { session.open(camera.id) }
        runCurrent()
        val opened = provider.opens.last().succeed(capabilities = capabilities)
        runCurrent()
        assertIs<CameraSessionState.Open>(result.getCompleted())
        return opened
    }

    @Test
    fun aSystemWithNoCamerasListsNoneAndFindsNone() = runTest {
        val provider = FakeCameraProvider(cameras = emptyList())
        val session = sessionOn(provider)

        assertEquals(emptyList<CameraInfo>(), session.cameras.value)
        assertEquals(
            CameraSessionState.Failed(CameraId("0"), CameraFailure.NotFound),
            session.open(CameraId("0")))
        assertEquals(
            CameraSessionState.Failed(CameraId("0"), CameraFailure.NotFound), session.state.value)
        assertTrue(provider.opens.isEmpty(), "the platform is never asked")
    }

    @Test
    fun aCameraTheSystemDoesNotHaveIsNotFound() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)

        assertEquals(
            CameraSessionState.Failed(CameraId("9"), CameraFailure.NotFound),
            session.open(CameraId("9")))
        assertTrue(provider.opens.isEmpty())
    }

    @Test
    fun aBusyCameraFailsToOpenAndOpensOnceFree() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)

        val result = async { session.open(BACK.id) }
        runCurrent()
        assertEquals(CameraSessionState.Opening(BACK), session.state.value)
        provider.opens.single().fail(CameraFailure.InUse)
        runCurrent()

        val busy = CameraSessionState.Failed(BACK.id, CameraFailure.InUse)
        assertEquals(busy, result.getCompleted())
        assertEquals(busy, session.state.value)
        assertEquals(0, provider.opens.single().cancels, "a failed open has nothing to give up")

        val camera = openNow(session, provider, BACK)
        assertEquals(0, camera.closes)
    }

    @Test
    fun aCameraTakenByAnotherAppIsInterruptedAndComesBack() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val camera = openNow(session, provider, BACK)
        val open = session.state.value

        provider.opens.single().callback.onInterrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP)
        runCurrent()

        val interrupted = assertIs<CameraSessionState.Interrupted>(session.state.value)
        val unavailable = Capability.Unavailable(
            UnavailableReason.Interrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP))
        assertEquals(InterruptionReason.IN_USE_BY_ANOTHER_APP, interrupted.reason)
        assertEquals(BACK, interrupted.camera)
        assertEquals(unavailable, interrupted.capabilities.photo)
        assertEquals(unavailable, interrupted.capabilities.video)
        assertEquals(unavailable, interrupted.capabilities.zoomRatio)
        assertEquals(0, camera.closes, "an interrupted camera stays open")

        provider.opens.single().callback.onInterruptionEnded()
        runCurrent()

        assertEquals(open, session.state.value)
    }

    @Test
    fun unpluggingAnOpenCameraDisconnectsItAndPluggingItBackInReopensIt() = runTest {
        val provider = FakeCameraProvider(cameras = listOf(WEBCAM))
        val session = sessionOn(provider)
        val saved = WEBCAM.id.value
        val camera = openNow(session, provider, WEBCAM, WEBCAM_CAPABILITIES)

        provider.unplug(WEBCAM)
        runCurrent()

        assertEquals(
            CameraSessionState.Failed(WEBCAM.id, CameraFailure.Disconnected), session.state.value)
        assertEquals(1, camera.closes)

        // The platform's own report of the unplug comes after the session's; it changes nothing.
        provider.opens.single().fail(CameraFailure.Disconnected)
        runCurrent()
        assertEquals(1, camera.closes)
        assertEquals(
            CameraSessionState.Failed(WEBCAM.id, CameraFailure.Disconnected), session.state.value)

        assertEquals(
            CameraSessionState.Failed(WEBCAM.id, CameraFailure.NotFound),
            session.open(CameraId(saved)))

        provider.plugIn(WEBCAM)
        runCurrent()
        val result = async { session.open(CameraId(saved)) }
        runCurrent()
        provider.opens.last().succeed(capabilities = WEBCAM_CAPABILITIES)
        runCurrent()
        assertEquals(
            CameraSessionState.Open(WEBCAM, WEBCAM.formats.first(), WEBCAM_CAPABILITIES),
            result.getCompleted())
    }

    @Test
    fun thePlatformReportingAnUnplugDisconnectsTheCamera() = runTest {
        val provider = FakeCameraProvider(cameras = listOf(WEBCAM))
        val session = sessionOn(provider)
        val camera = openNow(session, provider, WEBCAM, WEBCAM_CAPABILITIES)

        provider.opens.single().fail(CameraFailure.Disconnected)
        runCurrent()
        provider.unplug(WEBCAM)
        runCurrent()

        assertEquals(
            CameraSessionState.Failed(WEBCAM.id, CameraFailure.Disconnected), session.state.value)
        assertEquals(1, camera.closes)
    }

    @Test
    fun unpluggingACameraAsItOpensGivesUpTheOpen() = runTest {
        val provider = FakeCameraProvider(cameras = listOf(WEBCAM))
        val session = sessionOn(provider)

        val result = async { session.open(WEBCAM.id) }
        runCurrent()
        provider.unplug(WEBCAM)
        runCurrent()

        val disconnected = CameraSessionState.Failed(WEBCAM.id, CameraFailure.Disconnected)
        assertEquals(disconnected, result.getCompleted())
        assertEquals(1, provider.opens.single().cancels)

        val late = provider.opens.single().succeed(capabilities = WEBCAM_CAPABILITIES)
        runCurrent()
        assertEquals(1, late.closes, "a camera opened after the unplug is closed at once")
        assertEquals(disconnected, session.state.value)
    }

    @Test
    fun aSingleLensCameraReportsWhatItCannotDoAsUnsupported() = runTest {
        val provider = FakeCameraProvider(cameras = listOf(WEBCAM))
        val session = sessionOn(provider)

        val only = session.cameras.value.single()
        assertEquals(listOf(CameraLens(1f)), only.lenses)
        assertEquals(
            CameraSessionState.Failed(FRONT.id, CameraFailure.NotFound), session.open(FRONT.id))

        openNow(session, provider, WEBCAM, WEBCAM_CAPABILITIES)
        assertEquals(
            CameraSessionState.Open(WEBCAM, WEBCAM.formats.first(), WEBCAM_CAPABILITIES),
            session.state.value)

        // An interruption makes unavailable only what the camera could otherwise do.
        provider.opens.single().callback.onInterrupted(InterruptionReason.BACKGROUND)
        runCurrent()
        val interrupted = assertIs<CameraSessionState.Interrupted>(session.state.value)
        assertEquals(Capability.Unsupported, interrupted.capabilities.zoomRatio)
        assertEquals(Capability.Unsupported, interrupted.capabilities.exposureCompensation)
        assertEquals(Capability.Unsupported, interrupted.capabilities.audio)
        assertEquals(
            Capability.Unavailable(UnavailableReason.Interrupted(InterruptionReason.BACKGROUND)),
            interrupted.capabilities.photo)
    }

    @Test
    fun cancellingAnOpenGivesItUpAndClosesTheCameraIfItOpensLate() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)

        val caller = launch { session.open(BACK.id) }
        runCurrent()
        assertEquals(CameraSessionState.Opening(BACK), session.state.value)

        caller.cancel()
        runCurrent()

        assertTrue(caller.isCancelled)
        assertEquals(CameraSessionState.Closed, session.state.value)
        assertEquals(1, provider.opens.single().cancels)

        val late = provider.opens.single().succeed()
        runCurrent()
        assertEquals(1, late.closes)
        assertEquals(CameraSessionState.Closed, session.state.value)
    }

    @Test
    fun closingAnOpenUnderWayAnswersItsCaller() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)

        val result = async { session.open(BACK.id) }
        runCurrent()
        session.close()
        runCurrent()

        assertEquals(CameraSessionState.Closed, result.getCompleted())
        assertEquals(CameraSessionState.Closed, session.state.value)
        assertEquals(1, provider.opens.single().cancels)

        val late = provider.opens.single().succeed()
        runCurrent()
        assertEquals(1, late.closes)
    }

    @Test
    fun callbacksAfterCloseChangeNothingAndReleaseNothingTwice() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val camera = openNow(session, provider, BACK)

        session.close()
        runCurrent()
        assertEquals(1, camera.closes)
        assertEquals(CameraSessionState.Closed, session.state.value)

        val callback = provider.opens.single().callback
        callback.onCapabilitiesChanged(PHONE_CAPABILITIES)
        callback.onInterrupted(InterruptionReason.SYSTEM_PRESSURE)
        callback.onInterruptionEnded()
        callback.onFailed(CameraFailure.SystemError(4))
        val second = provider.opens.single().succeed()
        session.close()
        runCurrent()

        assertEquals(CameraSessionState.Closed, session.state.value)
        assertEquals(1, camera.closes)
        assertEquals(1, second.closes)
    }

    @Test
    fun openingAnotherCameraClosesTheFirst() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val back = openNow(session, provider, BACK)

        val front = openNow(session, provider, FRONT)

        assertEquals(1, back.closes)
        assertEquals(0, front.closes)
        assertEquals(FRONT, assertIs<CameraSessionState.Open>(session.state.value).camera)

        provider.opens.first().fail(CameraFailure.Disconnected)
        runCurrent()
        assertEquals(FRONT, assertIs<CameraSessionState.Open>(session.state.value).camera)
    }

    @Test
    fun aSecondOpenReplacesOneUnderWay() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)

        val first = async { session.open(BACK.id) }
        runCurrent()
        val second = async { session.open(FRONT.id) }
        runCurrent()

        assertEquals(CameraSessionState.Closed, first.getCompleted())
        assertEquals(1, provider.opens[0].cancels)
        assertEquals(CameraSessionState.Opening(FRONT), session.state.value)

        val late = provider.opens[0].succeed()
        provider.opens[1].succeed()
        runCurrent()

        assertEquals(1, late.closes)
        assertEquals(FRONT, assertIs<CameraSessionState.Open>(second.getCompleted()).camera)
    }

    @Test
    fun aCameraStoppedForAnUnnamedReasonIsInterruptedAndComesBack() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val camera = openNow(session, provider, BACK)
        val open = session.state.value

        provider.opens.single().callback.onInterrupted(InterruptionReason.OTHER)
        runCurrent()

        val interrupted = assertIs<CameraSessionState.Interrupted>(session.state.value)
        assertEquals(InterruptionReason.OTHER, interrupted.reason)
        assertEquals(
            Capability.Unavailable(UnavailableReason.Interrupted(InterruptionReason.OTHER)),
            interrupted.capabilities.photo)
        assertEquals(0, camera.closes, "an interrupted camera stays open")

        provider.opens.single().callback.onInterruptionEnded()
        runCurrent()

        assertEquals(open, session.state.value)
    }

    @Test
    fun anInterruptionAsTheCameraOpensShowsOnceItHasOpened() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)

        val result = async { session.open(BACK.id) }
        runCurrent()
        provider.opens.single().callback.onInterrupted(InterruptionReason.MULTITASKING)
        runCurrent()
        assertEquals(CameraSessionState.Opening(BACK), session.state.value)

        provider.opens.single().succeed()
        runCurrent()

        val interrupted = assertIs<CameraSessionState.Interrupted>(result.getCompleted())
        assertEquals(InterruptionReason.MULTITASKING, interrupted.reason)
    }

    @Test
    fun withoutCameraPermissionTheOpenFailsBeforeThePlatformIsAsked() = runTest {
        val provider = FakeCameraProvider(camera = PermissionStatus.REQUESTABLE)
        val session = sessionOn(provider)

        assertEquals(
            CameraSessionState.Failed(
                BACK.id, CameraFailure.PermissionDenied(PermissionStatus.REQUESTABLE)),
            session.open(BACK.id))
        assertTrue(provider.opens.isEmpty())

        provider.permissions.getValue(Permission.CAMERA).value = PermissionStatus.GRANTED
        runCurrent()
        openNow(session, provider, BACK)
    }

    @Test
    fun losingCameraPermissionClosesTheCamera() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val camera = openNow(session, provider, BACK)

        provider.permissions.getValue(Permission.CAMERA).value = PermissionStatus.DENIED
        runCurrent()

        assertEquals(
            CameraSessionState.Failed(
                BACK.id, CameraFailure.PermissionDenied(PermissionStatus.DENIED)),
            session.state.value)
        assertEquals(1, camera.closes)
    }

    @Test
    fun soundFollowsTheMicrophonePermission() = runTest {
        val provider = FakeCameraProvider(microphone = PermissionStatus.REQUESTABLE)
        val microphone = provider.permissions.getValue(Permission.MICROPHONE)
        val session = sessionOn(provider)
        openNow(session, provider, BACK)

        fun capabilities() = when (val state = session.state.value) {
            is CameraSessionState.Open -> state.capabilities
            is CameraSessionState.Interrupted -> state.capabilities
            else -> error("not open: $state")
        }
        fun needs(status: PermissionStatus) = Capability.Unavailable(
            UnavailableReason.PermissionRequired(Permission.MICROPHONE, status))

        assertEquals(needs(PermissionStatus.REQUESTABLE), capabilities().audio)
        assertEquals(Capability.Supported(Unit), capabilities().video)

        microphone.value = PermissionStatus.GRANTED
        runCurrent()
        assertEquals(PHONE_CAPABILITIES, capabilities())

        microphone.value = PermissionStatus.DENIED
        runCurrent()
        assertEquals(needs(PermissionStatus.DENIED), capabilities().audio)

        // Interrupted, the permission is still what sound waits on, as the app can act on it.
        provider.opens.single().callback.onInterrupted(InterruptionReason.BACKGROUND)
        runCurrent()
        assertEquals(needs(PermissionStatus.DENIED), capabilities().audio)
    }

    @Test
    fun aCameraWithNoMicrophoneHasNoSoundWhateverThePermission() = runTest {
        val provider = FakeCameraProvider(
            cameras = listOf(WEBCAM), microphone = PermissionStatus.DENIED)
        val session = sessionOn(provider)

        openNow(session, provider, WEBCAM, WEBCAM_CAPABILITIES)

        val open = assertIs<CameraSessionState.Open>(session.state.value)
        assertEquals(Capability.Unsupported, open.capabilities.audio)
    }

    @Test
    fun capabilitiesFollowTheActiveCombination() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val (still, uhd) = BACK.formats
        // In 4K, this camera zooms less far and can't take pictures.
        val uhdCapabilities = PHONE_CAPABILITIES.copy(
            zoomRatio = Capability.Supported(SupportedRange(0.5f..6f, 0f)),
            photo = Capability.Unavailable(UnavailableReason.Combination))

        val inUhd = async { session.open(BACK.id, uhd) }
        runCurrent()
        assertEquals(uhd, provider.opens.last().format)
        provider.opens.last().succeed(capabilities = uhdCapabilities)
        runCurrent()
        assertEquals(CameraSessionState.Open(BACK, uhd, uhdCapabilities), inUhd.getCompleted())

        val inStill = async { session.open(BACK.id, still) }
        runCurrent()
        provider.opens.last().succeed()
        runCurrent()
        assertEquals(CameraSessionState.Open(BACK, still, PHONE_CAPABILITIES), inStill.getCompleted())

        // The platform changing what the camera can do where it is, as a second camera starting
        // beside it would.
        provider.opens.last().callback.onCapabilitiesChanged(uhdCapabilities)
        runCurrent()
        assertEquals(CameraSessionState.Open(BACK, still, uhdCapabilities), session.state.value)
    }

    /**
     * A format the platform moves the open camera to, as iOS's session moves to the photo preset
     * for Live Photos, is the one published; a late report from an earlier open is not.
     */
    @Test
    fun aFormatThePlatformMovesToIsPublished() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val (still, uhd) = BACK.formats
        val inUhd = async { session.open(BACK.id, uhd) }
        runCurrent()
        val first = provider.opens.last()
        first.succeed()
        runCurrent()
        assertEquals(CameraSessionState.Open(BACK, uhd, PHONE_CAPABILITIES), inUhd.getCompleted())

        first.callback.onFormatChanged(still)
        runCurrent()
        assertEquals(CameraSessionState.Open(BACK, still, PHONE_CAPABILITIES), session.state.value)

        val front = async { session.open(FRONT.id) }
        runCurrent()
        provider.opens.last().succeed()
        runCurrent()
        val opened = front.getCompleted()
        first.callback.onFormatChanged(still)
        runCurrent()
        assertEquals(opened, session.state.value)
    }

    @Test
    fun aFormatTheCameraDoesNotListFailsBeforeThePlatformIsAsked() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)

        assertEquals(
            CameraSessionState.Failed(FRONT.id, CameraFailure.UnsupportedFormat),
            session.open(FRONT.id, BACK.formats.first()))
        assertTrue(provider.opens.isEmpty())
    }

    @Test
    fun withNoFormatAskedForThePlatformChooses() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)

        val result = async { session.open(BACK.id) }
        runCurrent()
        assertEquals(null, provider.opens.single().format)
        provider.opens.single().succeed(format = BACK.formats[1])
        runCurrent()

        assertEquals(BACK.formats[1], assertIs<CameraSessionState.Open>(result.getCompleted()).format)
    }

    @Test
    fun endingTheSessionClosesTheOpenCamera() = runTest {
        val provider = FakeCameraProvider()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val session = CameraSession(provider, scope)
        runCurrent()
        val camera = openNow(session, provider, BACK)

        scope.cancel()
        runCurrent()

        assertEquals(1, camera.closes)
        assertEquals(CameraSessionState.Closed, session.state.value)
        assertEquals(CameraSessionState.Closed, session.open(BACK.id))
    }

    @Test
    fun endingTheSessionAnswersAnOpenUnderWayAndClosesItsCameraWhenItOpensLate() = runTest {
        val provider = FakeCameraProvider()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val session = CameraSession(provider, scope)
        runCurrent()
        val result = async { session.open(BACK.id) }
        runCurrent()

        scope.cancel()
        runCurrent()

        assertEquals(CameraSessionState.Closed, result.getCompleted())
        assertEquals(1, provider.opens.single().cancels)
        // With the session gone, a camera the platform opens late is closed where it's reported.
        val late = provider.opens.single().succeed()
        assertEquals(1, late.closes)
        assertEquals(CameraSessionState.Closed, session.state.value)
    }

    @Test
    fun callbacksFromOtherThreadsReleaseEveryCameraButTheOneOpen() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        repeat(40) { i ->
            launch { session.open(if (i % 2 == 0) BACK.id else FRONT.id) }
            runCurrent()
        }
        val opens = provider.opens.toList()

        // Every open answers at once, from threads of its own, while the session takes them.
        val cameras = withContext(Dispatchers.Default) {
            opens.map { open ->
                async {
                    open.callback.onInterrupted(InterruptionReason.SYSTEM_PRESSURE)
                    open.succeed().also { open.callback.onInterruptionEnded() }
                }
            }.awaitAll()
        }
        runCurrent()

        assertEquals(FRONT, assertIs<CameraSessionState.Open>(session.state.value).camera)
        assertEquals(List(39) { 1 } + 0, cameras.map { it.closes })
        assertEquals(List(39) { 1 } + 0, opens.map { it.cancels })

        session.close()
        runCurrent()
        assertEquals(1, cameras.last().closes)
    }

    /**
     * A platform that opens a camera only once its preview is on screen, as Android's CameraView
     * does, has the preview shown from the start of the open, and taken away the moment the open
     * is given up, before the platform is told.
     */
    @Test
    fun aPreviewNeededToOpenIsShownFromTheStartAndGoesWithTheOpen() = runTest {
        val provider = FakeCameraProvider()
        val preview = FakePreview(null)
        provider.pendingPreview = preview
        val session = sessionOn(provider)

        launch { session.open(BACK.id) }
        runCurrent()
        assertEquals(CameraSessionState.Opening(BACK), session.state.value)
        assertEquals(preview, session.preview.value, "shown while the camera opens")

        session.close()
        runCurrent()
        assertEquals(null, session.preview.value)
        assertEquals(1, provider.opens.single().cancels)

        val reopened = async { session.open(BACK.id) }
        runCurrent()
        provider.opens.last().succeed(preview = preview)
        runCurrent()
        assertIs<CameraSessionState.Open>(reopened.getCompleted())
        assertEquals(preview, session.preview.value, "and while it streams")
    }

    /**
     * What the platform learns of a camera as it opens, such as Android's lenses, reaches the
     * open state, whichever of the two the platform reports first.
     */
    @Test
    fun whatThePlatformLearnsOfTheOpenCameraReachesTheState() = runTest {
        val listed = BACK.copy(lenses = listOf(CameraLens(1f)))
        val learned = BACK
        val provider = FakeCameraProvider(cameras = listOf(listed, FRONT))
        val session = sessionOn(provider)

        val result = async { session.open(BACK.id) }
        runCurrent()
        provider.cameraList.value = listOf(learned, FRONT)
        provider.opens.single().succeed()
        runCurrent()
        assertEquals(learned, assertIs<CameraSessionState.Open>(result.getCompleted()).camera)

        val later = learned.copy(lenses = listOf(CameraLens(0.6f), CameraLens(1f)))
        provider.cameraList.value = listOf(later, FRONT)
        runCurrent()
        assertEquals(later, assertIs<CameraSessionState.Open>(session.state.value).camera)
    }
}
