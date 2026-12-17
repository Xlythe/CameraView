package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import com.xlythe.camera.compose.Devices.threeLensPhone
import com.xlythe.camera.compose.Devices.usb
import com.xlythe.camera.compose.RecordingCallback.Companion.INTERRUPTION_ENDED
import com.xlythe.camera.compose.RecordingCallback.Companion.OPENED
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import platform.AVFoundation.AVAuthorizationStatusRestricted
import platform.AVFoundation.AVCaptureSessionInterruptionReasonAudioDeviceInUseByAnotherClient
import platform.AVFoundation.AVCaptureSessionInterruptionReasonVideoDeviceInUseByAnotherClient
import platform.AVFoundation.AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableDueToSystemPressure
import platform.AVFoundation.AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableInBackground
import platform.AVFoundation.AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableWithMultipleForegroundApps
import platform.AVFoundation.AVErrorApplicationIsNotAuthorizedToUseDevice
import platform.AVFoundation.AVErrorDeviceAlreadyUsedByAnotherSession
import platform.AVFoundation.AVErrorDeviceInUseByAnotherApplication
import platform.AVFoundation.AVErrorDeviceNotConnected
import platform.AVFoundation.AVErrorDeviceWasDisconnected
import platform.AVFoundation.AVErrorMediaServicesWereReset
import platform.AVFoundation.AVErrorSessionHardwareCostOverage
import platform.AVFoundation.AVErrorUnsupportedDeviceActiveFormat
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The iOS provider's side of each open, against a stand-in for AVFoundation: what it asks of
 * AVFoundation on the session queue, and what it reports back, through errors, interruptions,
 * resets and every way of letting a camera go.
 */
class IosCameraProviderTest {
    /** Where a test's inset goes. */
    private val BOUNDS = Rect(0.55f, 0.6f, 0.95f, 0.9f)

    /** The stand-in for AVFoundation. */
    private val system = FakeCaptureSystem(threeLensPhone + usb)

    /** The session queue, run by hand. */
    private val queue = ManualQueue()

    /** The main thread, run by hand. */
    private val main = ManualQueue()

    /** The provider under test. */
    private val provider = IosCameraProvider(system, queue, main)

    /** The listed camera with [id]. */
    private fun camera(id: String): CameraInfo =
        provider.cameras.value.first { it.id == CameraId(id) }

    /** Opens [id] in [format], runs the queue, and returns what was reported. */
    private fun openNow(id: String = "triple", format: CameraFormat? = null): RecordingCallback {
        val callback = RecordingCallback()
        provider.open(camera(id), format, callback)
        queue.runAll()
        return callback
    }

    /**
     * A panorama's stitcher is told the camera's real angle of view, narrowed as it zooms, and
     * nothing where the camera doesn't say.
     */
    @Test
    fun theCaptureKnowsTheCamerasAngleOfView() = runBlocking {
        val unsaid = assertNotNull(openNow().opened)
        assertNull(unsaid.capture?.frameFieldOfView())
        unsaid.close()
        system.angleOfView = 70f
        val capture = assertNotNull(openNow("f").opened?.capture)
        assertEquals(70f, assertNotNull(capture.frameFieldOfView()), 0.001f)
        system.sessions.last().zoomFactor = 2.0
        // tan(35°) / 2 is tan(19.29°).
        assertEquals(38.58f, assertNotNull(capture.frameFieldOfView()), 0.05f)
    }

    /**
     * A device that runs two cameras at once lists, on each, the cameras it can stream beside it;
     * one that runs a camera at a time lists none. An inset set while a camera streams alone asks
     * for it to open again, in a session made for both, which streams the second camera's frames
     * to the inset; taking the inset off stops them, and asks for nothing more.
     */
    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun anInsetStreamsTheSecondCameraInASessionMadeForBoth() {
        val single = openNow()
        assertEquals(Capability.Unsupported, assertNotNull(single.capabilities).recordingInset)
        assertNotNull(single.opened).close()
        queue.runAll()
        system.partners["triple"] = listOf("f")
        system.partners["f"] = listOf("triple")

        val alone = openNow("triple")
        assertEquals(Capability.Supported(listOf(CameraId("f"))), assertNotNull(alone.capabilities).recordingInset)
        assertNull(system.sessions.last().inset, "no second camera until one's asked for")
        // Not listed: the camera itself, which streams on as it is.
        assertFalse(provider.setRecordingInset(RecordingInset(CameraId("triple"), BOUNDS)))
        queue.runAll()

        assertTrue(provider.setRecordingInset(RecordingInset(CameraId("f"), BOUNDS)), "opens again")
        queue.runAll()
        assertNotNull(alone.opened).close()
        queue.runAll()
        openNow("triple")
        val both = assertNotNull(system.sessions.last().inset)
        assertEquals("f", both.uniqueId)
        assertNotNull(both.listener, "the second camera's frames go to the inset")
        assertFalse(provider.setRecordingInset(RecordingInset(CameraId("f"), BOUNDS)), "already streaming")

        assertFalse(provider.setRecordingInset(null))
        queue.runAll()
        assertNull(both.listener)
    }

    @Test
    fun theCamerasAreListedFromTheStart() {
        assertEquals(
            listOf("triple", "f", "usb"), provider.cameras.value.map { it.id.value })
    }

    /**
     * Opening configures and starts a session on the queue, not on the caller's thread, and
     * reports the format the session chose and what the camera can do there.
     */
    @Test
    fun anOpenRunsOnTheQueueAndReportsWhatTheSessionChose() {
        system.nextConfiguration = { device, _ ->
            Configuration.Done(device.formats[1], 1.0..123.75, -8f..8f)
        }
        val callback = RecordingCallback()
        provider.open(camera("triple"), null, callback)
        assertTrue(system.sessions.isEmpty(), "nothing until the queue runs")

        queue.runAll()

        val session = system.sessions.single()
        assertEquals("triple", session.device.uniqueId)
        assertNull(session.format, "the session's own choice")
        assertEquals(1, session.configures)
        assertEquals(1, session.starts)
        assertEquals(listOf<Any>(OPENED), callback.reports)
        assertEquals(CameraFormat(Resolution(1920, 1080), listOf(1f..30f, 1f..60f)), callback.format)
        assertEquals(
            Capability.Supported(SupportedRange(0.5f..61.875f, 0f)),
            callback.capabilities?.zoomRatio)
    }

    /**
     * An open camera shows its own session: its preview makes that session's layer, mirrored for
     * a front camera alone, on the frames the session streams, and lets it go on the main thread
     * once the camera closes.
     */
    @Test
    fun anOpenCameraShowsItsOwnSession() {
        val front = openNow("f")
        val preview = assertIs<IosCameraPreview>(front.opened?.preview)
        assertTrue(system.sessions.single().layers.isEmpty(), "nothing until a viewfinder shows it")
        preview.host()
        val layer = system.sessions.single().layers.single()
        assertTrue(layer.mirrored)
        assertEquals(Resolution(1920, 1080), preview.geometry.value?.buffer)

        assertTrue(layer.turnsWithDevice)
        assertIs<IosCameraPreview>(openNow("triple").opened?.preview).host()
        assertFalse(system.sessions.last().layers.single().mirrored)
        assertTrue(system.sessions.last().layers.single().turnsWithDevice)
        // A camera plugged in doesn't turn with the device, nor is it mirrored.
        assertIs<IosCameraPreview>(openNow("usb").opened?.preview).host()
        assertFalse(system.sessions.last().layers.single().mirrored)
        assertFalse(system.sessions.last().layers.single().turnsWithDevice)

        front.opened?.close()
        queue.runAll()
        assertEquals(1, system.sessions.first().releases)
        assertFalse(layer.released, "not until the main thread runs")
        main.runAll()
        assertTrue(layer.released)
    }

    /** A camera that fails before it opens has no preview to show. */
    @Test
    fun aFailedOpenHasNoPreview() {
        system.nextConfiguration = { _, _ -> Configuration.Failed(AVErrorDeviceInUseByAnotherApplication) }
        assertNull(openNow().opened)
        main.runAll()
        assertTrue(system.sessions.single().layers.isEmpty())
    }

    /** A format asked for opens in its full-range pixel format. */
    @Test
    fun aFormatAskedForOpensInItsFullRangePixelFormat() {
        val format = camera("triple").formats.first { it.resolution.width == 1920 }

        openNow(format = format)

        assertEquals(1, system.sessions.single().format?.index)
    }

    /** A format the camera doesn't list fails before AVFoundation is asked for a session. */
    @Test
    fun aFormatTheCameraDoesNotListFails() {
        val callback = openNow(format = CameraFormat(Resolution(640, 480), listOf(1f..30f)))

        assertEquals(listOf<Any>(CameraFailure.UnsupportedFormat), callback.reports)
        assertTrue(system.sessions.isEmpty())
    }

    /** Each error AVFoundation gives as it adds the camera is the failure an app can act on. */
    @Test
    fun configurationErrorsAreTheFailuresAnAppCanActOn() {
        val expected = mapOf(
            AVErrorDeviceInUseByAnotherApplication to CameraFailure.InUse,
            AVErrorDeviceAlreadyUsedByAnotherSession to CameraFailure.InUse,
            AVErrorDeviceWasDisconnected to CameraFailure.Disconnected,
            AVErrorDeviceNotConnected to CameraFailure.Disconnected,
            AVErrorUnsupportedDeviceActiveFormat to CameraFailure.UnsupportedFormat,
            AVErrorSessionHardwareCostOverage to
                CameraFailure.SystemError(AVErrorSessionHardwareCostOverage.toInt()),
        )
        for ((code, failure) in expected) {
            system.nextConfiguration = { _, _ -> Configuration.Failed(code) }
            val callback = openNow()

            assertEquals(listOf<Any>(failure), callback.reports, "error $code")
            assertEquals(1, system.sessions.last().releases, "error $code releases the session")
            assertEquals(0, system.sessions.last().starts, "error $code never starts it")
        }
    }

    /**
     * AVFoundation refusing an app the camera fails with the permission as it stands, or as
     * denied where it reads as granted, since the app can't use the camera either way.
     */
    @Test
    fun anUnauthorizedAppFailsWithThePermissionAsItStands() {
        system.nextConfiguration = { _, _ ->
            Configuration.Failed(AVErrorApplicationIsNotAuthorizedToUseDevice)
        }
        assertEquals(
            listOf<Any>(CameraFailure.PermissionDenied(PermissionStatus.DENIED)), openNow().reports)

        system.authorization[Permission.CAMERA] = AVAuthorizationStatusRestricted
        assertEquals(
            listOf<Any>(CameraFailure.PermissionDenied(PermissionStatus.RESTRICTED)),
            openNow().reports)
    }

    /** A camera unplugged between the session's look and the queue's turn has gone. */
    @Test
    fun aCameraGoneBeforeTheQueueRunsIsDisconnected() {
        val callback = RecordingCallback()
        provider.open(camera("usb"), null, callback)
        system.devices = threeLensPhone

        queue.runAll()

        assertEquals(listOf<Any>(CameraFailure.Disconnected), callback.reports)
    }

    /** Giving up before the queue gets to the open asks AVFoundation for nothing. */
    @Test
    fun givingUpBeforeTheQueueRunsAsksForNothing() {
        val callback = RecordingCallback()
        provider.open(camera("triple"), null, callback).cancel()

        queue.runAll()

        assertTrue(system.sessions.isEmpty())
        assertTrue(callback.reports.isEmpty())
    }

    /**
     * Giving up while the session starts, which blocks the queue, lets the session go as soon as
     * it has started, and reports nothing.
     */
    @Test
    fun givingUpWhileTheSessionStartsReleasesItAndReportsNothing() {
        val callback = RecordingCallback()
        var pending: PendingOpen? = null
        system.nextStart = { control ->
            control.isRunning = true
            pending?.cancel()
        }
        pending = provider.open(camera("triple"), null, callback)

        queue.runAll()

        assertEquals(1, system.sessions.single().releases)
        assertTrue(callback.reports.isEmpty())
    }

    /** Closing releases the session once, and nothing it says afterwards is passed on. */
    @Test
    fun closingReleasesOnceAndSilencesTheSession() {
        val callback = openNow()
        val session = system.sessions.single()

        callback.opened!!.close()
        callback.opened!!.close()
        queue.runAll()
        session.events.onInterrupted(AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableInBackground)
        session.events.onRuntimeError(AVErrorDeviceWasDisconnected)
        queue.runAll()

        assertEquals(1, session.releases)
        assertEquals(listOf<Any>(OPENED), callback.reports)
    }

    /** Each of AVFoundation's interruption reasons is the shared reason an app can explain. */
    @Test
    fun interruptionReasonsMapToTheSharedOnes() {
        val callback = openNow()
        val events = system.sessions.single().events
        val reasons = listOf(
            AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableInBackground,
            AVCaptureSessionInterruptionReasonVideoDeviceInUseByAnotherClient,
            AVCaptureSessionInterruptionReasonAudioDeviceInUseByAnotherClient,
            AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableWithMultipleForegroundApps,
            AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableDueToSystemPressure,
            // Sensitive content mitigation, iOS 26, and a reason from a later iOS.
            6L,
            99L,
        )
        for (reason in reasons) {
            events.onInterrupted(reason)
            events.onInterruptionEnded()
        }
        events.onInterrupted(null)
        queue.runAll()

        assertEquals(
            listOf<Any>(
                OPENED,
                InterruptionReason.BACKGROUND, INTERRUPTION_ENDED,
                InterruptionReason.IN_USE_BY_ANOTHER_APP, INTERRUPTION_ENDED,
                InterruptionReason.IN_USE_BY_ANOTHER_APP, INTERRUPTION_ENDED,
                InterruptionReason.MULTITASKING, INTERRUPTION_ENDED,
                InterruptionReason.SYSTEM_PRESSURE, INTERRUPTION_ENDED,
                InterruptionReason.OTHER, INTERRUPTION_ENDED,
                InterruptionReason.OTHER, INTERRUPTION_ENDED,
                InterruptionReason.OTHER,
            ),
            callback.reports)
    }

    /**
     * A session the system interrupts as it starts, as one started in the background is, opens
     * interrupted, and streams once the interruption ends.
     */
    @Test
    fun aSessionInterruptedAsItStartsOpensInterrupted() {
        system.nextStart = { control ->
            control.isInterrupted = true
            control.events.onInterrupted(
                AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableInBackground)
        }
        val callback = openNow()
        system.sessions.single().events.onInterruptionEnded()
        queue.runAll()

        assertEquals(
            listOf<Any>(OPENED, InterruptionReason.BACKGROUND, INTERRUPTION_ENDED), callback.reports)
    }

    /**
     * A session that neither runs nor is interrupted once started waits for AVFoundation to say
     * why: a runtime error fails it, and an interruption opens it interrupted.
     */
    @Test
    fun aSessionThatDoesNotRunWaitsForAVFoundationToSayWhy() {
        system.nextStart = {}
        val failed = openNow()
        assertTrue(failed.reports.isEmpty(), "waits")
        system.sessions.last().events.onRuntimeError(AVErrorDeviceInUseByAnotherApplication)
        queue.runAll()
        assertEquals(listOf<Any>(CameraFailure.InUse), failed.reports)
        assertEquals(1, system.sessions.last().releases)

        val interrupted = openNow()
        system.sessions.last().events.onInterrupted(
            AVCaptureSessionInterruptionReasonVideoDeviceInUseByAnotherClient)
        queue.runAll()
        assertEquals(
            listOf<Any>(OPENED, InterruptionReason.IN_USE_BY_ANOTHER_APP), interrupted.reports)
    }

    /**
     * After the media services reset, a session that ran is started once more, as AVFoundation
     * advises, and keeps going without a word to the app if it runs.
     */
    @Test
    fun aResetSessionThatRanStartsAgainQuietly() {
        val callback = openNow()
        val session = system.sessions.single()
        session.isRunning = false

        session.events.onRuntimeError(AVErrorMediaServicesWereReset)
        queue.runAll()

        assertEquals(2, session.starts)
        assertEquals(listOf<Any>(OPENED), callback.reports)
        assertEquals(0, session.releases)
    }

    /**
     * A session that throws as it starts fails the open instead of escaping the queue's block,
     * which would end the app, and the queue goes on to the next open.
     */
    @Test
    fun anOpenThatThrowsFailsAndTheQueueGoesOnToTheNext() {
        system.nextStart = { throw IllegalStateException("the session couldn't start") }

        val failed = openNow()

        assertEquals(listOf<Any>(CameraFailure.SystemError(0)), failed.reports)
        assertEquals(1, system.sessions.single().releases)
        system.nextStart = null
        assertEquals(listOf<Any>(OPENED), openNow().reports)
    }

    /** A reset session that throws as it starts again fails, and is let go. */
    @Test
    fun aResetSessionThatThrowsAsItStartsAgainFails() {
        // Runs the first time, and throws the second.
        system.nextStart = { control ->
            check(control.starts == 1) { "the media services are still resetting" }
            control.isRunning = true
        }
        val callback = openNow()
        val session = system.sessions.single()
        session.isRunning = false

        session.events.onRuntimeError(AVErrorMediaServicesWereReset)
        queue.runAll()

        assertEquals(listOf<Any>(OPENED, CameraFailure.SystemError(0)), callback.reports)
        assertEquals(1, session.releases)
    }

    /** A reset session that won't start again fails, and is let go. */
    @Test
    fun aResetSessionThatWillNotStartFails() {
        // Runs the first time only.
        system.nextStart = { control -> control.isRunning = control.starts == 1 }
        val callback = openNow()
        val session = system.sessions.single()
        session.isRunning = false

        session.events.onRuntimeError(AVErrorMediaServicesWereReset)
        queue.runAll()

        assertEquals(2, session.starts)
        assertEquals(
            listOf<Any>(OPENED, CameraFailure.SystemError(AVErrorMediaServicesWereReset.toInt())),
            callback.reports)
        assertEquals(1, session.releases)
    }

    /** A reset before the session ever ran isn't retried: it fails. */
    @Test
    fun aResetBeforeTheSessionRanFails() {
        system.nextStart = {}
        val callback = openNow()

        system.sessions.single().events.onRuntimeError(AVErrorMediaServicesWereReset)
        queue.runAll()

        assertEquals(1, system.sessions.single().starts)
        assertEquals(
            listOf<Any>(CameraFailure.SystemError(AVErrorMediaServicesWereReset.toInt())),
            callback.reports)
    }

    /** Any other runtime error fails the open camera with its meaning, and releases it. */
    @Test
    fun otherRuntimeErrorsFailTheCamera() {
        val callback = openNow()
        val session = system.sessions.single()

        session.events.onRuntimeError(AVErrorDeviceWasDisconnected)
        session.events.onRuntimeError(AVErrorDeviceInUseByAnotherApplication)
        queue.runAll()

        assertEquals(listOf<Any>(OPENED, CameraFailure.Disconnected), callback.reports)
        assertEquals(1, session.releases)
    }

    /**
     * A provider whose cameras take Live Photos only as [support] says, moving their sessions
     * from 1080p to 4032 x 3024 and back as the photo preset would.
     */
    private fun livePhotoProvider(support: LivePhotoSupport) = IosCameraProvider(
        system, queue, main, library = null,
        newCapture = { control, view ->
            val fake = control as FakeControl
            val photos = FakePhotoOutput(livePhotos = support) { inPhotoPreset ->
                fake.activeFormat = fake.device.formats[if (inPhotoPreset) 3 else 1]
            }
            IosCameraCapture(photos, control::recordingOutputs, view)
        },
    )

    /** Turns motion photos on or off on [opened]'s camera, running the queue, and returns how it went. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.setMotionPhoto(opened: RecordingCallback, enabled: Boolean): Result<Unit> {
        val control = assertNotNull(opened.opened?.cameraControl)
        val set = async { runCatching { control.setMotionPhoto(enabled) } }
        runCurrent()
        queue.runAll()
        runCurrent()
        return set.getCompleted()
    }

    /**
     * Motion photos on a camera that takes Live Photos only in the photo preset move its session
     * there while they're on, and the format it streams there is reported; turned off, the
     * session moves back and that's reported too.
     */
    @Test
    fun motionPhotosMoveTheSessionToThePhotoPresetAndBack() = runTest {
        system.nextConfiguration = { device, _ -> Configuration.Done(device.formats[1], 1.0..1.0, 0f..0f) }
        val provider = livePhotoProvider(LivePhotoSupport.PHOTO_PRESET)
        val callback = RecordingCallback()
        provider.open(provider.cameras.value.first { it.id == CameraId("triple") }, null, callback)
        queue.runAll()
        assertEquals(Capability.Supported(Unit), callback.capabilities?.motionPhoto)
        val opened = assertNotNull(callback.format)
        val device = system.sessions.single().device
        val photoPreset = cameraFormatOf(device, device.formats[3])
        assertTrue(photoPreset != opened, "the photo preset streams another format")

        assertTrue(setMotionPhoto(callback, true).isSuccess)
        assertEquals(photoPreset, callback.format)
        assertEquals(photoPreset, callback.reports.last())

        assertTrue(setMotionPhoto(callback, false).isSuccess)
        assertEquals(opened, callback.format)
        assertEquals(listOf<Any>(OPENED, photoPreset, opened), callback.reports)
    }

    /**
     * A camera opened in a format the app chose, which takes no Live Photos though the photo
     * preset would, says motion photos are unavailable in that combination, and refuses them;
     * a camera that takes none anywhere says it can't.
     */
    @Test
    fun motionPhotosOutsideTheirFormatAreUnavailableAndRefused() = runTest {
        val chosen = livePhotoProvider(LivePhotoSupport.NOT_IN_FORMAT)
        val inFormat = RecordingCallback()
        val triple = chosen.cameras.value.first { it.id == CameraId("triple") }
        chosen.open(triple, triple.formats[1], inFormat)
        queue.runAll()
        assertEquals(Capability.Unavailable(UnavailableReason.Combination), inFormat.capabilities?.motionPhoto)
        val refused = assertIs<ControlException>(setMotionPhoto(inFormat, true).exceptionOrNull())
        assertEquals(ControlFailure.Unavailable(UnavailableReason.Combination), refused.failure)
        assertEquals(listOf<Any>(OPENED), inFormat.reports, "the format stays")

        val never = livePhotoProvider(LivePhotoSupport.NEVER)
        val without = RecordingCallback()
        never.open(never.cameras.value.first { it.id == CameraId("triple") }, null, without)
        queue.runAll()
        assertEquals(Capability.Unsupported, without.capabilities?.motionPhoto)
        val unsupported = assertIs<ControlException>(setMotionPhoto(without, true).exceptionOrNull())
        assertEquals(ControlFailure.Unsupported, unsupported.failure)
    }
}
