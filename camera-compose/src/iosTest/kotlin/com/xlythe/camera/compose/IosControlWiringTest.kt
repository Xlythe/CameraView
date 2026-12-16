package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.Devices.threeLensPhone
import com.xlythe.camera.compose.Devices.usb
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The shared controls on the iOS provider, against a stand-in for AVFoundation's camera. */
@OptIn(ExperimentalCoroutinesApi::class)
class IosControlWiringTest {
    /** The stand-in for AVFoundation. */
    private val system = FakeCaptureSystem(threeLensPhone + usb).apply {
        nextConfiguration = { device, _ ->
            Configuration.Done(device.formats[1], 1.0..123.75, -8f..8f)
        }
    }

    /** The session queue, run by hand. */
    private val queue = ManualQueue()

    /** The main thread, run by hand. */
    private val main = ManualQueue()

    /** The provider under test. */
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

    /** Opens [id] and returns the open state. */
    private suspend fun TestScope.open(
        session: CameraSession,
        id: String,
    ): CameraSessionState.Open {
        val result = async { session.open(CameraId(id)) }
        settle()
        return assertIs<CameraSessionState.Open>(result.await())
    }

    /** An open camera reports the controls its device has, on the shared scale. */
    @Test
    fun anOpenCameraSaysWhichControlsItHas() = runTest {
        val open = open(session(), "triple")

        val capabilities = open.capabilities
        // The triple camera's wide lens takes over at a zoom factor of 2.
        assertEquals(
            Capability.Supported(SupportedRange(0.5f..61.875f, 0f)), capabilities.zoomRatio)
        assertEquals(Capability.Supported(Unit), capabilities.focusPoint)
        assertEquals(Capability.Supported(Unit), capabilities.meteringPoint)
        assertEquals(Capability.Supported(Unit), capabilities.focusLock)
        assertEquals(Capability.Supported(Unit), capabilities.exposureLock)
        assertEquals(Capability.Supported(Unit), capabilities.torch)
        assertEquals(Capability.NotImplemented, capabilities.lensSelection)
        assertEquals(2.0, system.sessions.single().settings?.mainLensFactor)
    }

    /** Each setter on the shared session reaches the camera's settings. */
    @Test
    fun eachSetterReachesTheCamera() = runTest {
        val session = session()
        open(session, "triple")
        val settings = system.sessions.single().settings!!

        assertEquals(2f, session.setZoomRatio(2f))
        assertEquals(-1.5f, session.setExposureCompensation(-1.5f))
        session.setTorchEnabled(true)
        session.setFocusLocked(true)
        assertTrue(session.focusAt(Offset(0.25f, 0.5f)))
        session.setExposureLocked(true)
        assertEquals(400f, session.setIso(400f))
        assertEquals(0.5f, session.setFocusDistance(0.5f))
        assertEquals(5000f, session.setColorTemperature(5000f))

        // The camera opens with its manual settings automatic, whatever the last app left.
        assertEquals(
            listOf(
                "reset manual", "zoom 4.0", "bias -1.5", "torch true", "focusLock true",
                "focus 0.25,0.5 focus meter holdFocus", "exposureLock true",
                "exposure iso 400.0 for 0.0025", "lens 0.5", "white 5000.0"),
            settings.calls)
        assertEquals(
            CameraControls(
                zoomRatio = 2f, exposureCompensation = -1.5f, torchEnabled = true,
                focusLocked = true, exposureLocked = true, iso = 400f, focusDistance = 0.5f,
                colorTemperature = 5000f),
            session.controls.value)
    }

    /** Holding one lens of a group isn't done on iOS yet, which the session says. */
    @Test
    fun aLensIsntHeldYet() = runTest {
        val session = session()
        val open = open(session, "triple")

        val failure = runCatching { session.setLens(open.camera.lenses.first()) }.exceptionOrNull()

        assertEquals(ControlFailure.NotImplemented, assertIs<ControlException>(failure).failure)
    }
}
