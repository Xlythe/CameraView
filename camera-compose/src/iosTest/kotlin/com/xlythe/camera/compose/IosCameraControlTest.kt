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

    @Test
    fun theManualRangesAreWhatTheCameraSays() {
        val capabilities = NONE.withControlsOf(FakeDeviceSettings())

        assertEquals(Capability.Supported(SupportedRange(32f..3200f, 0f)), capabilities.iso)
        assertEquals(
            Capability.Supported(SupportedRange(0.0001f..0.5f, 0f)), capabilities.exposureTime)
        assertEquals(
            Capability.Supported(FocusDistances(SupportedRange(0f..1f, 0f), calibrated = false)),
            capabilities.focusDistance)
        assertEquals(
            Capability.Supported(SupportedRange(3000f..8000f, 0f)), capabilities.colorTemperature)
    }

    @Test
    fun aCameraWithoutCustomExposureLensPositionOrGainsSaysSo() {
        val capabilities = NONE.withControlsOf(
            FakeDeviceSettings(
                isos = null, exposureDurations = null, lensPositionSupported = false,
                whiteBalanceGainsSupported = false))

        assertEquals(Capability.Unsupported, capabilities.iso)
        assertEquals(Capability.Unsupported, capabilities.exposureTime)
        assertEquals(Capability.Unsupported, capabilities.focusDistance)
        assertEquals(Capability.Unsupported, capabilities.colorTemperature)
    }

    @Test
    fun anIsoAloneKeepsTheMeteredExposureByItsDuration() = runTest {
        // Metered at ISO 100 for 1/100 s.
        val settings = FakeDeviceSettings()
        val control = IosCameraControl(settings)

        assertEquals(ManualExposure(400f, null), control.setManualExposure(400f, null))
        assertEquals(ManualExposure(400f, 0.02f), control.setManualExposure(400f, 0.02f))
        assertEquals(ManualExposure(null, null), control.setManualExposure(null, null))

        assertEquals(
            listOf(
                "exposure iso 400.0 for 0.0025", "exposure iso 400.0 for 0.019999999552965164",
                "exposure auto"),
            settings.calls)
    }

    @Test
    fun aDurationAloneKeepsTheMeteredExposureByItsIsoWithinTheRange() = runTest {
        val settings = FakeDeviceSettings()

        IosCameraControl(settings).setManualExposure(null, 0.0001f)

        // ISO 10000 would keep it, but the camera goes no higher than 3200, and no shorter than
        // its shortest duration, which the float a shade under it is held to.
        assertEquals(listOf("exposure iso 3200.0 for ${0.0001}"), settings.calls)
    }

    @Test
    fun aFocusDistanceIsTheLensPositionFromTheFarthest() = runTest {
        val settings = FakeDeviceSettings()
        val control = IosCameraControl(settings)

        assertEquals(0.25f, control.setFocusDistance(0.25f))
        assertEquals(null, control.setFocusDistance(null))
        assertEquals(5000f, control.setColorTemperature(5000f))
        assertEquals(null, control.setColorTemperature(null))
        control.reset()

        assertEquals(
            listOf("lens 0.75", "lens null", "white 5000.0", "white null", "reset manual"),
            settings.calls)
    }

    @Test
    fun aCameraWithoutCustomExposureRefusesIt() = runTest {
        val control = IosCameraControl(FakeDeviceSettings(isos = null, exposureDurations = null))

        val failure = assertFailsWith<ControlException> { control.setManualExposure(100f, null) }
        assertEquals(ControlFailure.Unsupported, failure.failure)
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
