package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.FRONT
import com.xlythe.camera.compose.FakeCameraProvider.Companion.PHONE_CAPABILITIES
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ControlTest {
    private fun TestScope.sessionOn(provider: FakeCameraProvider): CameraSession =
        CameraSession(provider, backgroundScope).also { runCurrent() }

    /** Opens [camera] with [control], able to do [capabilities], and returns its open. */
    private fun TestScope.openWith(
        session: CameraSession,
        provider: FakeCameraProvider,
        control: CameraControl?,
        capabilities: CameraCapabilities = EVERYTHING,
        camera: CameraInfo = BACK,
    ): FakeOpen {
        val result = async { session.open(camera.id) }
        runCurrent()
        val open = provider.opens.last()
        open.succeed(capabilities = capabilities, control = control)
        runCurrent()
        assertIs<CameraSessionState.Open>(result.getCompleted())
        return open
    }

    /** The failure [block] threw. */
    private suspend fun failureOf(block: suspend () -> Unit): ControlFailure =
        assertFailsWith<ControlException> { block() }.failure

    @Test
    fun everySetterReachesTheCameraAndShowsInTheControls() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)
        assertEquals(CameraControls(), session.controls.value)

        assertEquals(2f, session.setZoomRatio(2f))
        session.setTorchEnabled(true)
        session.setFocusLocked(true)
        session.setExposureLocked(true)
        assertEquals(1f, session.setExposureCompensation(1f))

        assertEquals(
            listOf("zoom 2.0", "torch true", "focus lock true", "exposure lock true",
                "exposure 1.0"),
            control.calls)
        assertEquals(
            CameraControls(
                zoomRatio = 2f, exposureCompensation = 1f, torchEnabled = true,
                focusLocked = true, exposureLocked = true),
            session.controls.value)
    }

    @Test
    fun videoModesReachTheCameraAndShowInTheControls() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control, VIDEO_MODES)

        session.setStabilization(Stabilization.PREVIEW)
        session.setDynamicRange(DynamicRange.HDR)
        session.setVideoFrameRate(24)
        session.setSlowMotionFrameRate(240)
        session.setStabilization(null)

        assertEquals(
            listOf("stabilization PREVIEW", "dynamic range HDR", "frame rates 24 null",
                "frame rates 24 240", "stabilization null"),
            control.calls)
        assertEquals(
            CameraControls(
                dynamicRange = DynamicRange.HDR, videoFrameRate = 24, slowMotionFrameRate = 240),
            session.controls.value)
    }

    @Test
    fun aVideoModeTheCameraLacksIsRefusedAndChangesNothing() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control, VIDEO_MODES)

        assertEquals(ControlFailure.Unsupported, failureOf { session.setStabilization(Stabilization.OPTICAL) })
        assertEquals(ControlFailure.Unsupported, failureOf { session.setDynamicRange(DynamicRange.LOG) })
        // A rate the camera doesn't list, though it lists others.
        assertEquals(ControlFailure.Unsupported, failureOf { session.setVideoFrameRate(25) })
        assertEquals(ControlFailure.Unsupported, failureOf { session.setSlowMotionFrameRate(960) })
        assertFailsWith<IllegalArgumentException> { session.setVideoFrameRate(0) }
        // Off and the camera's own are always taken.
        session.setDynamicRange(DynamicRange.SDR)
        session.setVideoFrameRate(null)

        assertEquals(listOf("dynamic range SDR", "frame rates null null"), control.calls)
        assertEquals(CameraControls(), session.controls.value)
    }

    @Test
    fun videoModesFollowTheirCapabilitiesReasons() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        openWith(
            session, provider, FakeCameraControl(),
            VIDEO_MODES.copy(
                stabilization = NO_STABILIZATION,
                slowMotionFrameRates = Capability.Unavailable(UnavailableReason.Combination)))

        assertEquals(
            ControlFailure.NotImplemented, failureOf { session.setStabilization(Stabilization.OFF) })
        assertEquals(
            ControlFailure.Unavailable(UnavailableReason.Combination),
            failureOf { session.setSlowMotionFrameRate(120) })
    }

    @Test
    fun aCameraOpensAtTheDefaultVideoModes() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        openWith(session, provider, FakeCameraControl(), VIDEO_MODES)
        session.setDynamicRange(DynamicRange.HDR)
        session.setSlowMotionFrameRate(120)

        openWith(session, provider, FakeCameraControl(), VIDEO_MODES, camera = FRONT)

        assertEquals(CameraControls(), session.controls.value)
    }

    @Test
    fun frameRatesAreTheOfferedOnesTheFormatRuns() {
        val (steady, slow) = frameRateCapabilities(listOf(15f..30f, 59.94f..59.94f))
        assertEquals(Capability.Supported(listOf(24, 25, 30, 60)), steady)
        assertEquals(Capability.Unsupported, slow)

        val (_, elsewhere) = frameRateCapabilities(listOf(30f..30f), listOf(30f..30f, 240f..240f))
        assertEquals(Capability.Unavailable(UnavailableReason.Combination), elsewhere)

        val (fast, fastSlow) = frameRateCapabilities(listOf(1f..240f))
        assertEquals(Capability.Supported(STEADY_FRAME_RATES), fast)
        assertEquals(Capability.Supported(listOf(120, 240)), fastSlow)

        assertEquals(Capability.Unsupported, frameRateCapabilities(emptyList()).first)
    }

    @Test
    fun aZoomIsHeldToTheCameraRange() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)

        assertEquals(10f, session.setZoomRatio(20f))
        assertEquals(0.5f, session.setZoomRatio(0.1f))
        for (ratio in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertFailsWith<IllegalArgumentException> { session.setZoomRatio(ratio) }
        }

        assertEquals(listOf("zoom 10.0", "zoom 0.5"), control.calls)
        assertEquals(0.5f, session.controls.value.zoomRatio)
    }

    @Test
    fun aCameraThatZoomsInStepsSaysWhichItTook() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl().apply { zoomsTo = { 1.98f } }
        openWith(session, provider, control)

        assertEquals(1.98f, session.setZoomRatio(2f))

        assertEquals(listOf("zoom 2.0"), control.calls)
        assertEquals(1.98f, session.controls.value.zoomRatio)
    }

    @Test
    fun anExposureCompensationKeepsToTheCameraSteps() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)
        val third = 1f / 3

        assertEquals(third, session.setExposureCompensation(0.4f))
        assertEquals(2 * third, session.setExposureCompensation(0.6f))
        assertEquals(-2f, session.setExposureCompensation(-5f))
        assertFailsWith<IllegalArgumentException> { session.setExposureCompensation(Float.NaN) }

        assertEquals(listOf("exposure $third", "exposure ${2 * third}", "exposure -2.0"), control.calls)
        assertEquals(-2f, session.controls.value.exposureCompensation)
    }

    @Test
    fun eachControlIsRefusedAsItsCapabilitySays() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        // The controls left out are the platform's NotImplemented.
        openWith(
            session, provider, control,
            PHONE_CAPABILITIES.copy(
                zoomRatio = Capability.Unsupported,
                exposureCompensation = Capability.Unavailable(UnavailableReason.Combination),
                torch = Capability.Unsupported))

        assertEquals(ControlFailure.Unsupported, failureOf { session.setZoomRatio(2f) })
        assertEquals(
            ControlFailure.Unavailable(UnavailableReason.Combination),
            failureOf { session.setExposureCompensation(1f) })
        assertEquals(ControlFailure.Unsupported, failureOf { session.setTorchEnabled(true) })
        assertEquals(ControlFailure.NotImplemented, failureOf { session.setFocusLocked(true) })
        assertEquals(ControlFailure.NotImplemented, failureOf { session.setExposureLocked(true) })
        assertEquals(ControlFailure.NotImplemented, failureOf { session.setLens(null) })
        assertEquals(
            ControlFailure.NotImplemented,
            failureOf { session.focusAt(Offset(0.5f, 0.5f)) })

        assertEquals(emptyList(), control.calls)
        assertEquals(CameraControls(), session.controls.value)
    }

    @Test
    fun aPlatformWithoutControlsSaysSoWhereTheCameraCould() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        openWith(session, provider, control = null)

        assertEquals(ControlFailure.NotImplemented, failureOf { session.setZoomRatio(2f) })
        assertEquals(ControlFailure.NotImplemented, failureOf { session.setTorchEnabled(true) })
        assertEquals(
            ControlFailure.NotImplemented,
            failureOf { session.focusAt(Offset(0.5f, 0.5f)) })
    }

    @Test
    fun controlsNeedAnOpenCamera() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        assertEquals(ControlFailure.CameraClosed, failureOf { session.setZoomRatio(2f) })

        val opening = async { session.open(BACK.id) }
        runCurrent()
        assertEquals(ControlFailure.CameraClosed, failureOf { session.setTorchEnabled(true) })
        provider.opens.single().succeed(capabilities = EVERYTHING, control = FakeCameraControl())
        runCurrent()
        assertIs<CameraSessionState.Open>(opening.getCompleted())

        session.close()
        runCurrent()
        assertEquals(
            ControlFailure.CameraClosed,
            failureOf { session.focusAt(Offset(0.5f, 0.5f)) })
    }

    @Test
    fun controlsWaitOutAnInterruption() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        val open = openWith(session, provider, control)

        open.callback.onInterrupted(InterruptionReason.BACKGROUND)
        runCurrent()
        val interrupted =
            ControlFailure.Unavailable(UnavailableReason.Interrupted(InterruptionReason.BACKGROUND))
        assertEquals(interrupted, failureOf { session.setZoomRatio(2f) })
        assertEquals(interrupted, failureOf { session.focusAt(Offset(0.5f, 0.5f)) })

        open.callback.onInterruptionEnded()
        runCurrent()
        assertEquals(2f, session.setZoomRatio(2f))
        assertEquals(listOf("zoom 2.0"), control.calls)
    }

    @Test
    fun aFocusUnderWayEndsAsTheCameraClosesOrIsInterrupted() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val open = openWith(session, provider, FakeCameraControl())

        val interrupted = async { runCatching { session.focusAt(Offset(0.5f, 0.5f)) } }
        runCurrent()
        assertFalse(interrupted.isCompleted, "it waits for the camera's answer")
        open.callback.onInterrupted(InterruptionReason.SYSTEM_PRESSURE)
        runCurrent()
        assertEquals(
            ControlFailure.Unavailable(
                UnavailableReason.Interrupted(InterruptionReason.SYSTEM_PRESSURE)),
            assertIs<ControlException>(interrupted.getCompleted().exceptionOrNull()).failure)

        open.callback.onInterruptionEnded()
        runCurrent()
        val closed = async { runCatching { session.focusAt(Offset(0.5f, 0.5f)) } }
        runCurrent()
        session.close()
        runCurrent()
        assertEquals(
            ControlFailure.CameraClosed,
            assertIs<ControlException>(closed.getCompleted().exceptionOrNull()).failure)
    }

    @Test
    fun aSetterUnderWayAsTheCameraClosesFailsAndTheControlsGoBackToTheDefaults() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)
        session.setTorchEnabled(true)
        control.holding = true

        val zoom = async { runCatching { session.setZoomRatio(2f) } }
        runCurrent()
        session.close()
        runCurrent()
        control.release()
        runCurrent()

        assertEquals(
            ControlFailure.CameraClosed,
            assertIs<ControlException>(zoom.getCompleted().exceptionOrNull()).failure)
        assertEquals(CameraControls(), session.controls.value)
    }

    @Test
    fun settersReachTheCameraOneAtATimeInTheOrderCalled() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)
        control.holding = true

        val first = async { session.setZoomRatio(2f) }
        val second = async { session.setTorchEnabled(true) }
        val third = async { session.setZoomRatio(3f) }
        runCurrent()
        assertEquals(listOf("zoom 2.0"), control.calls)
        control.release()
        runCurrent()
        assertEquals(listOf("zoom 2.0", "torch true"), control.calls)
        assertEquals(2f, first.getCompleted())
        assertEquals(2f, session.controls.value.zoomRatio)
        control.release()
        runCurrent()
        control.release()
        runCurrent()

        assertEquals(listOf("zoom 2.0", "torch true", "zoom 3.0"), control.calls)
        second.getCompleted()
        assertEquals(3f, third.getCompleted())
        assertEquals(CameraControls(zoomRatio = 3f, torchEnabled = true), session.controls.value)
    }

    @Test
    fun aCancelledSetterThatReachedTheCameraStillShowsAndOneThatDidntNeverReachesIt() =
        runTest {
            val provider = FakeCameraProvider()
            val session = sessionOn(provider)
            val control = FakeCameraControl()
            openWith(session, provider, control)
            control.holding = true

            val reached = launch { session.setZoomRatio(2f) }
            val waiting = launch { session.setZoomRatio(3f) }
            runCurrent()
            reached.cancel()
            waiting.cancel()
            runCurrent()
            control.release()
            runCurrent()

            assertTrue(reached.isCancelled)
            assertTrue(waiting.isCancelled)
            assertEquals(listOf("zoom 2.0"), control.calls)
            assertEquals(2f, session.controls.value.zoomRatio, "the camera was zoomed")
        }

    @Test
    fun aNewFocusReplacesOneStillFocusingWithoutWaitingForSetters() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)
        control.holding = true
        launch { session.setZoomRatio(2f) }

        val first = async { session.focusAt(Offset(0.25f, 0.5f)) }
        runCurrent()
        val second = async { session.focusAt(Offset(0.75f, 0.5f)) }
        runCurrent()
        assertFalse(first.getCompleted(), "the camera dropped the first point for the second")
        control.answerFocus(locked = true)
        runCurrent()

        assertTrue(second.getCompleted())
        assertEquals(listOf("zoom 2.0", "focus 0.25,0.5", "focus 0.75,0.5"), control.calls)
        control.release()
    }

    @Test
    fun aFocusMetersWhereTheCameraCantFocusAndNeedsAPointInTheFrame() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl().apply { focusAnswersAtOnce = false }
        val open = openWith(
            session, provider, control, EVERYTHING.copy(focusPoint = Capability.Unsupported))

        assertFalse(session.focusAt(Offset(0f, 1f)))
        for (outside in listOf(Offset(1.5f, 0.5f), Offset(-0.1f, 0f), Offset(0.5f, Float.NaN))) {
            assertFailsWith<IllegalArgumentException> { session.focusAt(outside) }
        }
        open.callback.onCapabilitiesChanged(
            EVERYTHING.copy(
                focusPoint = Capability.Unsupported, meteringPoint = Capability.Unsupported))
        runCurrent()
        assertEquals(
            ControlFailure.Unsupported,
            failureOf { session.focusAt(Offset(0.5f, 0.5f)) })

        assertEquals(listOf("focus 0.0,1.0"), control.calls)
    }

    @Test
    fun aHeldLensHoldsTheZoomAtItsRatioUntilLetGo() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        val open = openWith(session, provider, control)
        session.setZoomRatio(2f)

        session.setLens(CameraLens(3f))
        assertEquals(CameraControls(zoomRatio = 3f, lens = CameraLens(3f)), session.controls.value)
        // The platform says a held lens rules out zooming.
        open.callback.onCapabilitiesChanged(
            EVERYTHING.copy(zoomRatio = Capability.Unavailable(UnavailableReason.Combination)))
        runCurrent()
        assertEquals(
            ControlFailure.Unavailable(UnavailableReason.Combination),
            failureOf { session.setZoomRatio(1f) })
        assertFailsWith<IllegalArgumentException> { session.setLens(CameraLens(2f)) }

        session.setLens(null)
        assertEquals(CameraControls(zoomRatio = 3f), session.controls.value)
        assertEquals(listOf("zoom 2.0", "lens 3.0", "lens null"), control.calls)
    }

    @Test
    fun aNewCameraOpensAtTheDefaults() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val back = FakeCameraControl()
        openWith(session, provider, back)
        session.setZoomRatio(2f)
        session.setTorchEnabled(true)

        val front = FakeCameraControl()
        openWith(session, provider, front, camera = FRONT)
        assertEquals(CameraControls(), session.controls.value)
        session.setExposureLocked(true)

        assertEquals(listOf("zoom 2.0", "torch true"), back.calls)
        assertEquals(listOf("exposure lock true"), front.calls)
        assertEquals(CameraControls(exposureLocked = true), session.controls.value)
    }

    @Test
    fun aNarrowerRangeHoldsTheControlsToIt() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val open = openWith(session, provider, FakeCameraControl())
        session.setZoomRatio(8f)
        session.setExposureCompensation(2f)

        open.callback.onCapabilitiesChanged(
            EVERYTHING.copy(
                zoomRatio = Capability.Supported(SupportedRange(1f..5f, 0f)),
                exposureCompensation = Capability.Supported(SupportedRange(-1f..1f, 0.5f))))
        runCurrent()

        assertEquals(CameraControls(zoomRatio = 5f, exposureCompensation = 1f), session.controls.value)
    }

    @Test
    fun aControlTheCameraRefusesLeavesTheControlsAsTheyWere() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)

        control.refusal = ControlException(ControlFailure.CameraClosed)
        assertEquals(ControlFailure.CameraClosed, failureOf { session.setTorchEnabled(true) })
        assertEquals(CameraControls(), session.controls.value)

        session.setTorchEnabled(true)
        assertTrue(session.controls.value.torchEnabled)
    }

    companion object {
        /** Everything a phone's back camera can do, with every control. */
        /** A camera with some of each video mode. */
        val VIDEO_MODES = PHONE_CAPABILITIES.copy(
            stabilization = Stabilization.entries.associateWith {
                if (it == Stabilization.OPTICAL) Capability.Unsupported else Capability.Supported(Unit)
            },
            dynamicRanges = DynamicRange.entries.associateWith {
                if (it == DynamicRange.LOG) Capability.Unsupported else Capability.Supported(Unit)
            },
            videoFrameRates = Capability.Supported(listOf(24, 30, 60)),
            slowMotionFrameRates = Capability.Supported(listOf(120, 240)),
        )

        val EVERYTHING = PHONE_CAPABILITIES.copy(
            focusPoint = Capability.Supported(Unit),
            meteringPoint = Capability.Supported(Unit),
            focusLock = Capability.Supported(Unit),
            exposureLock = Capability.Supported(Unit),
            torch = Capability.Supported(Unit),
            lensSelection = Capability.Supported(Unit),
        )
    }
}
