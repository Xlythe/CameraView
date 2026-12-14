package com.xlythe.camera.compose

import com.xlythe.camera.compose.Devices.threeLensPhone
import com.xlythe.camera.compose.Devices.usb
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVAuthorizationStatusDenied
import platform.AVFoundation.AVAuthorizationStatusNotDetermined
import platform.AVFoundation.AVAuthorizationStatusRestricted
import platform.AVFoundation.AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableInBackground
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shared session on the iOS provider, against a stand-in for AVFoundation: permissions as
 * the system prompt answers them, cameras plugged in and out, and the app going to the
 * background and back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IosSessionTest {
    /** The stand-in for AVFoundation. */
    private val system = FakeCaptureSystem(threeLensPhone + usb)

    /** The session queue, run by hand. */
    private val queue = ManualQueue()

    /** The main thread, run by hand. */
    private val main = ManualQueue()

    /** The provider under test, following the system as it does while composed. */
    private val provider = IosCameraProvider(system, queue, main).also { it.watch() }

    /** A session on the provider, with its loop running. */
    private fun TestScope.session(): CameraSession =
        CameraSession(provider, backgroundScope).also { runCurrent() }

    /** Runs the queue and the session until neither has anything left to do. */
    private fun TestScope.settle() {
        do {
            queue.runAll()
            runCurrent()
        } while (!queue.isIdle)
    }

    /** Each of AVFoundation's authorization states is the shared one an app acts on. */
    @Test
    fun authorizationStatesMapToWhatAnAppCanDo() {
        val expected = mapOf(
            AVAuthorizationStatusAuthorized to PermissionStatus.GRANTED,
            AVAuthorizationStatusNotDetermined to PermissionStatus.REQUESTABLE,
            AVAuthorizationStatusDenied to PermissionStatus.DENIED,
            AVAuthorizationStatusRestricted to PermissionStatus.RESTRICTED,
            // One this library doesn't know yet reads as denied, so nothing opens on a guess.
            7L to PermissionStatus.DENIED,
        )
        for ((status, permission) in expected) {
            assertEquals(permission, permissionStatusOf(status), "status $status")
            system.authorization[Permission.MICROPHONE] = status
            assertEquals(
                permission, provider.permissionStatus(Permission.MICROPHONE).value, "read again")
        }
    }

    /**
     * Until the user answers the system's prompt, opening fails as requestable and AVFoundation
     * is never asked; once they allow it, the app comes back to the active state, the session
     * hears so, and the camera opens.
     */
    @Test
    fun theCameraOpensOnceThePromptIsAnswered() = runTest {
        system.authorization[Permission.CAMERA] = AVAuthorizationStatusNotDetermined
        val session = session()
        val permission = provider.permissionStatus(Permission.CAMERA)

        assertEquals(
            CameraSessionState.Failed(
                CameraId("triple"), CameraFailure.PermissionDenied(PermissionStatus.REQUESTABLE)),
            session.open(CameraId("triple")))
        assertTrue(system.sessions.isEmpty(), "AVFoundation is never asked")

        system.authorization[Permission.CAMERA] = AVAuthorizationStatusAuthorized
        system.listener!!.onActive()
        assertEquals(PermissionStatus.GRANTED, permission.value, "heard without another look")

        val result = async { session.open(CameraId("triple")) }
        settle()
        assertIs<CameraSessionState.Open>(result.await())
    }

    /** Refused at the prompt, opening fails as denied: only the system's settings can help. */
    @Test
    fun aRefusalFailsAsDenied() = runTest {
        val session = session()
        system.authorization[Permission.CAMERA] = AVAuthorizationStatusDenied
        system.listener!!.onActive()

        assertEquals(
            CameraSessionState.Failed(
                CameraId("triple"), CameraFailure.PermissionDenied(PermissionStatus.DENIED)),
            session.open(CameraId("triple")))
    }

    /** Sound needs the microphone's permission, which the session says is missing. */
    @Test
    fun soundNeedsTheMicrophonesPermission() = runTest {
        system.authorization[Permission.MICROPHONE] = AVAuthorizationStatusDenied
        val session = session()
        val result = async { session.open(CameraId("triple")) }
        settle()

        val audio = assertIs<CameraSessionState.Open>(result.await()).capabilities.audio
        val reason = assertIs<UnavailableReason.PermissionRequired>(
            assertIs<Capability.Unavailable>(audio).reason)
        assertEquals(Permission.MICROPHONE, reason.permission)
        assertEquals(PermissionStatus.DENIED, reason.status)
    }

    /** A device without a microphone records no sound. */
    @Test
    fun aDeviceWithoutAMicrophoneRecordsNoSound() = runTest {
        system.hasMicrophone = false
        val session = session()
        val result = async { session.open(CameraId("triple")) }
        settle()

        val capabilities = assertIs<CameraSessionState.Open>(result.await()).capabilities
        assertEquals(Capability.Unsupported, capabilities.audio)
        assertEquals(Capability.Supported(Unit), capabilities.video)
    }

    /**
     * A camera plugged into an iPad is listed as it arrives and unlisted as it goes, and an open
     * one fails as disconnected, its session let go.
     */
    @Test
    fun aCameraPluggedInAndOutComesAndGoes() = runTest {
        system.devices = threeLensPhone
        system.listener!!.onDevicesChanged(gone = null)
        settle()
        val session = session()
        assertEquals(listOf("triple", "f"), session.cameras.value.map { it.id.value })

        system.devices = threeLensPhone + usb
        system.listener!!.onDevicesChanged(gone = null)
        settle()
        assertEquals(listOf("triple", "f", "usb"), session.cameras.value.map { it.id.value })

        val result = async { session.open(CameraId("usb")) }
        settle()
        assertIs<CameraSessionState.Open>(result.await())

        // Said gone while AVFoundation still lists it for a moment.
        system.listener!!.onDevicesChanged(gone = "usb")
        settle()
        assertEquals(listOf("triple", "f"), session.cameras.value.map { it.id.value })
        assertEquals(
            CameraSessionState.Failed(CameraId("usb"), CameraFailure.Disconnected),
            session.state.value)
        assertEquals(1, system.sessions.single().releases)
    }

    /**
     * The app going to the background interrupts the camera, which stays open with its controls
     * unavailable for the reason, and streams again when the app comes back.
     */
    @Test
    fun theBackgroundInterruptsTheCameraUntilTheAppComesBack() = runTest {
        system.nextConfiguration = { device, _ ->
            Configuration.Done(device.formats[1], 1.0..10.0, -2f..2f)
        }
        val session = session()
        val result = async { session.open(CameraId("triple")) }
        settle()
        val open = assertIs<CameraSessionState.Open>(result.await())
        val events = system.sessions.single().events

        events.onInterrupted(AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableInBackground)
        settle()
        val interrupted = assertIs<CameraSessionState.Interrupted>(session.state.value)
        assertEquals(InterruptionReason.BACKGROUND, interrupted.reason)
        assertEquals(
            Capability.Unavailable(UnavailableReason.Interrupted(InterruptionReason.BACKGROUND)),
            interrupted.capabilities.zoomRatio)

        events.onInterruptionEnded()
        settle()
        assertEquals(open, session.state.value)
        assertEquals(0, system.sessions.single().releases, "the camera was never let go")
    }

    /** Closing the session's camera lets the capture session go, once. */
    @Test
    fun closingLetsTheCaptureSessionGo() = runTest {
        val session = session()
        val result = async { session.open(CameraId("f")) }
        settle()
        assertIs<CameraSessionState.Open>(result.await())

        session.close()
        settle()

        assertEquals(CameraSessionState.Closed, session.state.value)
        assertEquals(1, system.sessions.single().releases)
    }

    /**
     * AVFoundation opens a camera without a viewfinder, so the session has nothing to show while
     * it opens.
     */
    @Test
    fun nothingIsShownWhileTheCameraOpens() = runTest {
        val session = session()
        val result = async { session.open(CameraId("f")) }
        runCurrent()

        assertIs<CameraSessionState.Opening>(session.state.value)
        assertNull(session.preview.value)

        settle()
        assertIs<CameraSessionState.Open>(result.await())
    }

    /** Stopping following the system stops hearing it. */
    @Test
    fun unwatchingStopsFollowingTheSystem() {
        provider.unwatch()

        assertNull(system.listener)
        assertEquals(1, system.unwatches)
    }
}
