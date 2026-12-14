@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVAuthorizationStatusDenied
import platform.AVFoundation.AVAuthorizationStatusNotDetermined
import platform.AVFoundation.AVAuthorizationStatusRestricted
import platform.AVFoundation.AVCaptureDeviceWasConnectedNotification
import platform.AVFoundation.AVCaptureDeviceWasDisconnectedNotification
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureSessionErrorKey
import platform.AVFoundation.AVCaptureSessionInterruptionEndedNotification
import platform.AVFoundation.AVCaptureSessionInterruptionReasonKey
import platform.AVFoundation.AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableWithMultipleForegroundApps
import platform.AVFoundation.AVCaptureSessionRuntimeErrorNotification
import platform.AVFoundation.AVCaptureSessionWasInterruptedNotification
import platform.AVFoundation.AVErrorMediaServicesWereReset
import platform.AVFoundation.AVErrorUnknown
import platform.AVFoundation.AVFoundationErrorDomain
import platform.Foundation.NSError
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSThread
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AVFoundation itself, in the simulator: what can run without a camera. Discovery, the
 * authorization read, the session's and the system's notifications as AVFoundation and UIKit post
 * them, and the serial queue every session runs on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AvfCaptureSystemTest {
    /** Waits up to five seconds for [count] signals from other threads, and says if they came. */
    private class Latch(private val count: Int) {
        /** Signalled once per call to [countDown]. */
        private val semaphore = dispatch_semaphore_create(0)

        /** Signals once. */
        fun countDown() {
            dispatch_semaphore_signal(semaphore)
        }

        /** Whether every signal came in time. */
        fun await(): Boolean = (1..count).all {
            dispatch_semaphore_wait(semaphore, dispatch_time(DISPATCH_TIME_NOW, 5_000_000_000)) == 0L
        }
    }

    /** What a session's notifications reach, in order. */
    private class RecordingEvents : SessionEvents {
        /** Each event, described. */
        val events = mutableListOf<String>()

        override fun onInterrupted(reason: Long?) {
            events += "interrupted $reason"
        }

        override fun onInterruptionEnded() {
            events += "ended"
        }

        override fun onRuntimeError(code: Long) {
            events += "error $code"
        }
    }

    /** The simulator has no camera, so discovery lists none, and the provider lists none. */
    @Test
    fun theSimulatorListsNoCameras() {
        assertEquals(emptyList(), AvfCaptureSystem.devices())
        assertEquals(
            emptyList(), IosCameraProvider(AvfCaptureSystem, dispatchQueue("test"), mainQueue).cameras.value)
    }

    /** The authorization AVFoundation reports is one of its four, read as its shared state. */
    @Test
    fun theAuthorizationIsReadAsItsSharedState() {
        val provider = IosCameraProvider(AvfCaptureSystem, dispatchQueue("test"), mainQueue)
        for (permission in Permission.entries) {
            val raw = AvfCaptureSystem.authorizationStatus(permission)
            assertTrue(
                raw in listOf(
                    AVAuthorizationStatusNotDetermined, AVAuthorizationStatusRestricted,
                    AVAuthorizationStatusDenied, AVAuthorizationStatusAuthorized),
                "$permission is $raw")
            assertEquals(permissionStatusOf(raw), provider.permissionStatus(permission).value)
        }
    }

    /**
     * Opening a camera in the simulator fails as the shared session says it must: for the
     * permission where it isn't granted, else because there's no such camera.
     */
    @Test
    fun opensInTheSimulatorFailWithoutACrash() = runTest {
        val provider = IosCameraProvider(AvfCaptureSystem, dispatchQueue("test"), mainQueue)
        val session = CameraSession(provider, backgroundScope).also { runCurrent() }
        val status = permissionStatusOf(AvfCaptureSystem.authorizationStatus(Permission.CAMERA))

        assertEquals(
            CameraSessionState.Failed(
                CameraId("com.apple.avfoundation.avcapturedevice.built-in_video:0"),
                if (status == PermissionStatus.GRANTED) {
                    CameraFailure.NotFound
                } else {
                    CameraFailure.PermissionDenied(status)
                }),
            session.open(CameraId("com.apple.avfoundation.avcapturedevice.built-in_video:0")))
    }

    /** AVFoundation has no session for a camera it doesn't have. */
    @Test
    fun noSessionIsMadeForACameraThatIsNotThere() {
        assertNull(AvfCaptureSystem.newSession("no such camera", null, RecordingEvents()))
    }

    /**
     * A real session's interruptions and runtime errors, posted as AVFoundation posts them,
     * reach its events with their reasons and codes; another session's don't, and none do once
     * it's closed.
     */
    @Test
    fun aSessionsNotificationsReachItsEvents() {
        val session = AVCaptureSession()
        val other = AVCaptureSession()
        val events = RecordingEvents()
        val center = NSNotificationCenter.defaultCenter
        val observation = observeSession(session, events)

        center.postNotificationName(
            AVCaptureSessionWasInterruptedNotification, session,
            mapOf<Any?, Any?>(
                AVCaptureSessionInterruptionReasonKey to NSNumber(
                    long = AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableWithMultipleForegroundApps)))
        center.postNotificationName(AVCaptureSessionInterruptionEndedNotification, session)
        center.postNotificationName(AVCaptureSessionWasInterruptedNotification, session)
        center.postNotificationName(
            AVCaptureSessionRuntimeErrorNotification, session,
            mapOf<Any?, Any?>(
                AVCaptureSessionErrorKey to NSError(
                    AVFoundationErrorDomain, AVErrorMediaServicesWereReset, null)))
        center.postNotificationName(AVCaptureSessionRuntimeErrorNotification, session)
        center.postNotificationName(AVCaptureSessionInterruptionEndedNotification, other)
        observation.close()
        center.postNotificationName(AVCaptureSessionInterruptionEndedNotification, session)

        assertEquals(
            listOf(
                "interrupted 4",
                "ended",
                "interrupted null",
                "error $AVErrorMediaServicesWereReset",
                "error $AVErrorUnknown",
            ),
            events.events)
    }

    /**
     * Watching hears cameras plugged in and out and the app becoming active or coming to the
     * foreground, as AVFoundation and UIKit post them, until it's closed.
     */
    @Test
    fun watchingHearsCamerasAndTheApp() {
        val heard = mutableListOf<String>()
        val center = NSNotificationCenter.defaultCenter
        val watch = AvfCaptureSystem.watch(object : SystemListener {
            override fun onDevicesChanged(gone: String?) {
                heard += "devices $gone"
            }

            override fun onActive() {
                heard += "active"
            }
        })

        center.postNotificationName(AVCaptureDeviceWasConnectedNotification, null)
        // Posted without the device, which AVFoundation's own observers need to be a real one.
        center.postNotificationName(AVCaptureDeviceWasDisconnectedNotification, null)
        center.postNotificationName(UIApplicationDidBecomeActiveNotification, null)
        center.postNotificationName(UIApplicationWillEnterForegroundNotification, null)
        watch.close()
        center.postNotificationName(AVCaptureDeviceWasConnectedNotification, null)
        center.postNotificationName(UIApplicationDidBecomeActiveNotification, null)

        assertEquals(listOf("devices null", "devices null", "active", "active"), heard)
    }

    /**
     * The session queue runs every block in the order queued, one at a time, off the main
     * thread, where starting a session may block.
     */
    @Test
    fun theSessionQueueRunsInOrderOffTheMainThread() {
        val queue = dispatchQueue("test")
        val ran = mutableListOf<Int>()
        var onMain = false
        var overlapping = false
        var running = false
        val latch = Latch(100)
        repeat(100) { i ->
            queue.async {
                if (running) overlapping = true
                running = true
                if (NSThread.isMainThread) onMain = true
                ran += i
                running = false
                latch.countDown()
            }
        }

        assertTrue(latch.await(), "every block ran")
        assertEquals((0 until 100).toList(), ran)
        assertFalse(onMain)
        assertFalse(overlapping)
    }

    /** A real session starts and stops on the session queue in the simulator. */
    @Test
    fun aSessionStartsAndStopsOnTheQueue() {
        val queue = dispatchQueue("test")
        val session = AVCaptureSession()
        val latch = Latch(1)
        var runningAfterStop = true
        queue.async {
            session.startRunning()
            session.stopRunning()
            runningAfterStop = session.isRunning()
            latch.countDown()
        }

        assertTrue(latch.await())
        assertFalse(runningAfterStop)
    }
}
