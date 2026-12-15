package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IosCameraControlTest {
    @Test
    fun aGroupThatStartsAtAnUltraWideZoomsFromBelowOne() {
        val capabilities =
            NONE.withControlsOf(FakeDeviceSettings(zoomFactors = 1.0..20.0, mainLensFactor = 2.0))

        assertEquals(Capability.Supported(SupportedRange(0.5f..10f, 0f)), capabilities.zoomRatio)
    }

    @Test
    fun aZoomRatioIsTheMainLensFactorTimesOver() = runTest {
        val settings = FakeDeviceSettings(zoomFactors = 1.0..20.0, mainLensFactor = 2.0)
        val control = IosCameraControl(settings)

        assertEquals(1f, control.setZoomRatio(1f))
        assertEquals(0.5f, control.setZoomRatio(0.5f))
        assertEquals(10f, control.setZoomRatio(30f))

        assertEquals(listOf("zoom 2.0", "zoom 1.0", "zoom 20.0"), settings.calls)
    }

    @Test
    fun aZoomSaysWhatTheCameraTook() = runTest {
        val settings = FakeDeviceSettings(zoomFactors = 1.0..10.0).apply { zoomsTo = { 2.5 } }

        assertEquals(2.5f, IosCameraControl(settings).setZoomRatio(2.4f))
    }

    @Test
    fun aCameraThatDoesntZoomOrShiftItsExposureSaysSo() {
        val capabilities = NONE.withControlsOf(
            FakeDeviceSettings(zoomFactors = 1.0..1.0, exposureBiases = 0f..0f))

        assertEquals(Capability.Unsupported, capabilities.zoomRatio)
        assertEquals(Capability.Unsupported, capabilities.exposureCompensation)
    }

    @Test
    fun theCapabilitiesAreWhatTheCameraSays() {
        val capabilities = NONE.withControlsOf(
            FakeDeviceSettings(
                exposureBiases = -8f..8f, focusPointSupported = false,
                exposurePointSupported = true, focusLockSupported = true,
                exposureLockSupported = false, hasTorch = true))

        assertEquals(Capability.Supported(SupportedRange(-8f..8f, 0f)), capabilities.exposureCompensation)
        assertEquals(Capability.Unsupported, capabilities.focusPoint)
        assertEquals(Capability.Supported(Unit), capabilities.meteringPoint)
        assertEquals(Capability.Supported(Unit), capabilities.focusLock)
        assertEquals(Capability.Unsupported, capabilities.exposureLock)
        assertEquals(Capability.Supported(Unit), capabilities.torch)
        assertEquals(Capability.NotImplemented, capabilities.lensSelection)
    }

    @Test
    fun anExposureIsHeldToTheBiasesTheCameraTakes() = runTest {
        val settings = FakeDeviceSettings(exposureBiases = -2f..2f)
        val control = IosCameraControl(settings)

        control.setExposureCompensation(-1.5f)
        control.setExposureCompensation(5f)

        assertEquals(listOf("bias -1.5", "bias 2.0"), settings.calls)
    }

    @Test
    fun aFocusPointIsThePointOfInterestAsItIs() = runTest {
        val settings = FakeDeviceSettings()

        assertTrue(IosCameraControl(settings).focusAt(Offset(0.25f, 0.75f)))

        assertEquals(listOf("focus 0.25,0.75 focus meter"), settings.calls)
    }

    @Test
    fun aHeldFocusOrExposureIsAdjustedOnceAtANewPoint() = runTest {
        val settings = FakeDeviceSettings()
        val control = IosCameraControl(settings)

        control.setFocusLocked(true)
        control.focusAt(Offset(0.5f, 0.5f))
        control.setExposureLocked(true)
        control.setFocusLocked(false)
        control.focusAt(Offset(0.5f, 0.5f))

        assertEquals(
            listOf(
                "focusLock true", "focus 0.5,0.5 focus meter holdFocus",
                "exposureLock true", "focusLock false", "focus 0.5,0.5 focus meter holdExposure"),
            settings.calls)
    }

    @Test
    fun aCameraThatOnlyMetersAnswersFalse() = runTest {
        val settings = FakeDeviceSettings(focusPointSupported = false)

        assertFalse(IosCameraControl(settings).focusAt(Offset(0.5f, 0.5f)))

        assertEquals(listOf("focus 0.5,0.5 meter"), settings.calls)
    }

    @Test
    fun theTorchAndLocksReachTheCamera() = runTest {
        val settings = FakeDeviceSettings()
        val control = IosCameraControl(settings)

        control.setTorchEnabled(true)
        control.setTorchEnabled(false)
        control.setExposureLocked(true)

        assertEquals(listOf("torch true", "torch false", "exposureLock true"), settings.calls)
    }

    @Test
    fun aLensOfAGroupIsntHeldYet() = runTest {
        val failure = assertFailsWith<ControlException> {
            IosCameraControl(FakeDeviceSettings()).setLens(null)
        }

        assertEquals(ControlFailure.NotImplemented, failure.failure)
    }

    @Test
    fun aFocusThatScansAndStopsSettles() = runTest {
        var frames = 0

        assertTrue(focusSettles(scanning = { frames++ in 3..10 }))
        assertTrue(currentTime < FOCUS_SETTLE_MILLIS)
    }

    @Test
    fun aCameraAlreadyFocusedThereSettlesWithoutAScan() = runTest {
        assertTrue(focusSettles(scanning = { false }))
        assertTrue(currentTime >= FOCUS_SCAN_START_MILLIS)
    }

    @Test
    fun aFocusThatKeepsScanningIsntFound() = runTest {
        assertFalse(focusSettles(scanning = { true }))
        assertEquals(FOCUS_SETTLE_MILLIS, currentTime)
    }

    private companion object {
        /** Capabilities with none of the controls, for [withControlsOf] to fill in. */
        val NONE = CameraCapabilities(
            photo = Capability.NotImplemented,
            video = Capability.NotImplemented,
            audio = Capability.NotImplemented,
            zoomRatio = Capability.NotImplemented,
            exposureCompensation = Capability.NotImplemented,
        )
    }
}
