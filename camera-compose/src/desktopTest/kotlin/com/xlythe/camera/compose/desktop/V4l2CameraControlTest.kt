package com.xlythe.camera.compose.desktop

import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.ControlFailure
import com.xlythe.camera.compose.FocusDistances
import com.xlythe.camera.compose.ManualExposure
import com.xlythe.camera.compose.SupportedRange
import kotlinx.coroutines.test.runTest
import kotlin.math.log2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class V4l2CameraControlTest {
    @Test
    fun aUvcZoomIsTheFocalLengthOverTheShortest() = runTest {
        val camera = FakeV4l2(ZOOM to V4l2Control(100, 500, 1))
        val control = V4l2CameraControl(camera)

        assertEquals(
            Capability.Supported(SupportedRange(1f..5f, 0.01f)),
            NONE.withV4l2Controls(camera).zoomRatio)
        assertEquals(2.5f, control.setZoomRatio(2.5f))
        assertEquals(250, camera.values[ZOOM])
    }

    @Test
    fun aZoomInStepsSaysWhichItTook() = runTest {
        val camera = FakeV4l2(ZOOM to V4l2Control(100, 400, 50))

        assertEquals(2.5f, V4l2CameraControl(camera).setZoomRatio(2.4f))
        assertEquals(250, camera.values[ZOOM])
    }

    @Test
    fun aZoomWithoutAShortestFocalLengthIsntARatio() {
        val camera = FakeV4l2(ZOOM to V4l2Control(0, 10, 1))

        assertEquals(Capability.Unsupported, NONE.withV4l2Controls(camera).zoomRatio)
    }

    @Test
    fun anExposureBiasIsInThousandthsOfAnEv() = runTest {
        val camera = FakeV4l2(BIAS to V4l2Control(-2000, 2000, 333))

        val bias = Capability.Supported(SupportedRange(-2f..2f, 0.333f))
        assertEquals(bias, NONE.withV4l2Controls(camera).exposureCompensation)
        // A bracket steps the bias, where the desktop takes pictures.
        assertEquals(Capability.NotImplemented, NONE.withV4l2Controls(camera).exposureBracket)
        assertEquals(
            bias,
            NONE.copy(photo = Capability.Supported(Unit)).withV4l2Controls(camera).exposureBracket)
        V4l2CameraControl(camera).setExposureCompensation(0.666f)
        assertEquals(-2000 + 8 * 333, camera.values[BIAS])
    }

    /**
     * Without a bias, a bracket holds the metered exposure time times 2^EV, makes up with gain
     * what the time's range can't reach, and gives the camera back its automatic exposure and
     * gain once it ends. Only a camera whose exposure can't be set by hand has no bracket.
     */
    @Test
    fun aBracketWithoutABiasStepsTheMeteredTimeThenTheGain() = runTest {
        val camera = FakeV4l2(
            EXPOSURE_AUTO to V4l2Control(0, 3, 1, menu = setOf(1, 3)),
            EXPOSURE_TIME to V4l2Control(1, 5000, 1),
            GAIN to V4l2Control(0, 255, 1),
            AUTOGAIN to V4l2Control(0, 1, 1),
        ).apply {
            values[EXPOSURE_AUTO] = V4L2_EXPOSURE_APERTURE_PRIORITY
            values[EXPOSURE_TIME] = 1200
            values[GAIN] = 40
            values[AUTOGAIN] = 1
        }
        val photos = NONE.copy(photo = Capability.Supported(Unit))
        val span = log2(5000f)
        assertEquals(
            Capability.Supported(SupportedRange(-span..span, 0f)),
            photos.withV4l2Controls(camera).exposureBracket)

        val steps = V4l2CameraControl(camera).exposureSteps()
        assertEquals(V4L2_EXPOSURE_MANUAL, camera.values[EXPOSURE_AUTO])
        steps.step(-2f)
        assertEquals(300 to 40, camera.values[EXPOSURE_TIME] to camera.values[GAIN])
        steps.step(2f)
        assertEquals(4800 to 40, camera.values[EXPOSURE_TIME] to camera.values[GAIN])
        steps.step(3f)
        assertEquals(5000 to 77, camera.values[EXPOSURE_TIME] to camera.values[GAIN])
        assertEquals(0, camera.values[AUTOGAIN])
        steps.step(0f)
        assertEquals(1200 to 40, camera.values[EXPOSURE_TIME] to camera.values[GAIN])
        steps.finish(0f)
        assertEquals(V4L2_EXPOSURE_APERTURE_PRIORITY, camera.values[EXPOSURE_AUTO])
        assertEquals(1, camera.values[AUTOGAIN])
        assertEquals(40, camera.values[GAIN])

        val automaticOnly = FakeV4l2(EXPOSURE_AUTO to V4l2Control(3, 3, 1, menu = setOf(3)))
        assertEquals(Capability.Unsupported, photos.withV4l2Controls(automaticOnly).exposureBracket)
        assertEquals(
            Capability.Unsupported, photos.withoutManualControls().exposureBracket,
            "a camera that never lets go of its exposure")
    }

    @Test
    fun aWebcamWithoutControlsSaysSo() = runTest {
        val camera = FakeV4l2()
        val capabilities = NONE.withV4l2Controls(camera)

        assertEquals(Capability.Unsupported, capabilities.zoomRatio)
        assertEquals(Capability.Unsupported, capabilities.exposureCompensation)
        assertEquals(Capability.Unsupported, capabilities.focusPoint)
        assertEquals(Capability.Unsupported, capabilities.meteringPoint)
        assertEquals(Capability.Unsupported, capabilities.focusLock)
        assertEquals(Capability.Unsupported, capabilities.exposureLock)
        assertEquals(Capability.Unsupported, capabilities.torch)
        assertEquals(Capability.Unsupported, capabilities.lensSelection)
        assertEquals(Capability.Unsupported, capabilities.iso)
        assertEquals(Capability.Unsupported, capabilities.exposureTime)
        assertEquals(Capability.Unsupported, capabilities.focusDistance)
        assertEquals(Capability.Unsupported, capabilities.colorTemperature)
        val failure = assertFailsWith<ControlException> {
            V4l2CameraControl(camera).focusAt(Offset(0.5f, 0.5f))
        }
        assertEquals(ControlFailure.Unsupported, failure.failure)
    }

    @Test
    fun theThreeALockHoldsEachBitAlone() = runTest {
        val camera = FakeV4l2(LOCK to V4l2Control(0, V4L2_LOCK_EXPOSURE or V4L2_LOCK_FOCUS or 2, 1))
        val control = V4l2CameraControl(camera)
        val capabilities = NONE.withV4l2Controls(camera)

        assertEquals(Capability.Supported(Unit), capabilities.focusLock)
        assertEquals(Capability.Supported(Unit), capabilities.exposureLock)
        control.setFocusLocked(true)
        control.setExposureLocked(true)
        assertEquals(V4L2_LOCK_FOCUS or V4L2_LOCK_EXPOSURE, camera.values[LOCK])
        control.setFocusLocked(false)
        assertEquals(V4L2_LOCK_EXPOSURE, camera.values[LOCK])
    }

    @Test
    fun withoutALockAUvcCameraStopsFocusingByItself() = runTest {
        val camera = FakeV4l2(FOCUS_AUTO to V4l2Control(0, 1, 1))
        val control = V4l2CameraControl(camera)

        assertEquals(Capability.Supported(Unit), NONE.withV4l2Controls(camera).focusLock)
        control.setFocusLocked(true)
        assertEquals(0, camera.values[FOCUS_AUTO])
        control.setFocusLocked(false)
        assertEquals(1, camera.values[FOCUS_AUTO])
    }

    @Test
    fun withoutALockAUvcCameraHoldsTheExposureItReached() = runTest {
        val camera = FakeV4l2(
            EXPOSURE_AUTO to V4l2Control(0, 3, 1, menu = setOf(1, 3)),
            EXPOSURE_TIME to V4l2Control(3, 2047, 1),
        ).apply {
            values[EXPOSURE_AUTO] = V4L2_EXPOSURE_APERTURE_PRIORITY
            // What the automatic exposure chose, and what was last set by hand.
            values[EXPOSURE_TIME] = 156
            manualTime = 40
        }
        val control = V4l2CameraControl(camera)

        assertEquals(Capability.Supported(Unit), NONE.withV4l2Controls(camera).exposureLock)
        control.setExposureLocked(true)
        assertEquals(V4L2_EXPOSURE_MANUAL, camera.values[EXPOSURE_AUTO])
        assertEquals(156, camera.values[EXPOSURE_TIME])
        control.setExposureLocked(false)
        assertEquals(V4L2_EXPOSURE_APERTURE_PRIORITY, camera.values[EXPOSURE_AUTO])
    }

    @Test
    fun aTorchIsTheLedsTorchMode() = runTest {
        val camera = FakeV4l2(LED to V4l2Control(0, 2, 1, menu = setOf(0, 1, 2)))
        val control = V4l2CameraControl(camera)

        assertEquals(Capability.Supported(Unit), NONE.withV4l2Controls(camera).torch)
        control.setTorchEnabled(true)
        assertEquals(V4L2_FLASH_LED_MODE_TORCH, camera.values[LED])
        control.setTorchEnabled(false)
        assertEquals(V4L2_FLASH_LED_MODE_NONE, camera.values[LED])
    }

    @Test
    fun aCameraIsResetToTheDefaultsItOpensAt() = runTest {
        val camera = FakeV4l2(
            ZOOM to V4l2Control(100, 500, 1),
            BIAS to V4l2Control(-2000, 2000, 1),
            LOCK to V4l2Control(0, 7, 1),
            FOCUS_AUTO to V4l2Control(0, 1, 1),
            EXPOSURE_AUTO to V4l2Control(0, 3, 1, menu = setOf(1, 3)),
            EXPOSURE_TIME to V4l2Control(3, 2047, 1),
            LED to V4l2Control(0, 2, 1),
        ).apply {
            values += mapOf(
                ZOOM to 300, BIAS to -1000, LOCK to 5, FOCUS_AUTO to 0,
                EXPOSURE_AUTO to V4L2_EXPOSURE_MANUAL, LED to V4L2_FLASH_LED_MODE_TORCH)
        }

        V4l2CameraControl(camera).reset()

        assertEquals(
            mapOf(
                ZOOM to 100, BIAS to 0, LOCK to 0, FOCUS_AUTO to 1,
                EXPOSURE_AUTO to V4L2_EXPOSURE_APERTURE_PRIORITY, LED to V4L2_FLASH_LED_MODE_NONE),
            camera.values - EXPOSURE_TIME)
    }

    @Test
    fun aControlTheCameraRefusesToResetLeavesTheOthersReset() {
        val camera = FakeV4l2(
            ZOOM to V4l2Control(100, 500, 1),
            BIAS to V4l2Control(-2000, 2000, 1),
        ).apply {
            values += mapOf(ZOOM to 300, BIAS to -1000)
            refused += ZOOM
        }

        V4l2CameraControl(camera).reset()

        assertEquals(mapOf(ZOOM to 300, BIAS to 0), camera.values)
    }

    @Test
    fun anExposureTimeIsHeldInManualModeInV4l2sTenthsOfAMillisecond() = runTest {
        val camera = FakeV4l2(
            EXPOSURE_AUTO to V4l2Control(0, 3, 1, menu = setOf(1, 3)),
            EXPOSURE_TIME to V4l2Control(3, 2047, 1),
        ).apply { values[EXPOSURE_AUTO] = V4L2_EXPOSURE_APERTURE_PRIORITY }
        val control = V4l2CameraControl(camera)

        assertEquals(
            Capability.Supported(SupportedRange(0.0003f..0.2047f, 0.0001f)),
            NONE.withV4l2Controls(camera).exposureTime)
        assertEquals(ManualExposure(null, 0.0333f), control.setManualExposure(null, 1 / 30f))
        assertEquals(V4L2_EXPOSURE_MANUAL, camera.values[EXPOSURE_AUTO])
        assertEquals(333, camera.values[EXPOSURE_TIME])
        assertEquals(ManualExposure(null, null), control.setManualExposure(null, null))
        assertEquals(V4L2_EXPOSURE_APERTURE_PRIORITY, camera.values[EXPOSURE_AUTO])
    }

    @Test
    fun anExposureTimeLeavesTheGainToShutterPriorityWhereTheCameraHasIt() = runTest {
        val camera = FakeV4l2(
            EXPOSURE_AUTO to V4l2Control(0, 3, 1, menu = setOf(0, 1, 2, 3)),
            EXPOSURE_TIME to V4l2Control(1, 5000, 1),
        )
        val control = V4l2CameraControl(camera)

        control.setManualExposure(null, 0.01f)
        assertEquals(V4L2_EXPOSURE_SHUTTER_PRIORITY, camera.values[EXPOSURE_AUTO])
        assertEquals(100, camera.values[EXPOSURE_TIME])
        control.reset()
        assertEquals(V4L2_EXPOSURE_AUTO, camera.values[EXPOSURE_AUTO])
    }

    @Test
    fun aLockOnAnExposureSetByHandKeepsItWhenLetGo() = runTest {
        val camera = FakeV4l2(
            EXPOSURE_AUTO to V4l2Control(0, 3, 1, menu = setOf(1, 3)),
            EXPOSURE_TIME to V4l2Control(3, 2047, 1),
        )
        val control = V4l2CameraControl(camera)

        control.setManualExposure(null, 0.01f)
        control.setExposureLocked(true)
        control.setExposureLocked(false)
        assertEquals(V4L2_EXPOSURE_MANUAL, camera.values[EXPOSURE_AUTO])
        assertEquals(100, camera.values[EXPOSURE_TIME])
    }

    @Test
    fun aWebcamHasNoIsoButASensorDriversIsntMappedYet() = runTest {
        assertEquals(Capability.Unsupported, NONE.withV4l2Controls(FakeV4l2()).iso)
        assertEquals(
            Capability.NotImplemented,
            NONE.withV4l2Controls(FakeV4l2(ISO to V4l2Control(0, 4, 1, menu = setOf(0, 1)))).iso)
        val failure = assertFailsWith<ControlException> {
            V4l2CameraControl(FakeV4l2()).setManualExposure(100f, null)
        }
        assertEquals(ControlFailure.Unsupported, failure.failure)
    }

    @Test
    fun aFocusDistanceIsAShareOfTheCamerasPositionsTowardTheClosest() = runTest {
        val camera = FakeV4l2(
            FOCUS_AUTO to V4l2Control(0, 1, 1),
            FOCUS to V4l2Control(0, 250, 5),
        ).apply { values[FOCUS_AUTO] = 1 }
        val control = V4l2CameraControl(camera)

        assertEquals(
            Capability.Supported(FocusDistances(SupportedRange(0f..1f, 0.02f), calibrated = false)),
            NONE.withV4l2Controls(camera).focusDistance)
        assertEquals(0.4f, control.setFocusDistance(0.405f))
        assertEquals(0, camera.values[FOCUS_AUTO])
        assertEquals(100, camera.values[FOCUS])
        assertEquals(null, control.setFocusDistance(null))
        assertEquals(1, camera.values[FOCUS_AUTO])
    }

    @Test
    fun aColorTemperatureTurnsTheAutomaticWhiteBalanceOff() = runTest {
        val camera = FakeV4l2(
            WHITE_AUTO to V4l2Control(0, 1, 1),
            WHITE to V4l2Control(2000, 6500, 10),
        ).apply { values[WHITE_AUTO] = 1 }
        val control = V4l2CameraControl(camera)

        assertEquals(
            Capability.Supported(SupportedRange(2000f..6500f, 10f)),
            NONE.withV4l2Controls(camera).colorTemperature)
        assertEquals(4000f, control.setColorTemperature(4003f))
        assertEquals(0, camera.values[WHITE_AUTO])
        assertEquals(4000, camera.values[WHITE])
        assertEquals(null, control.setColorTemperature(null))
        assertEquals(1, camera.values[WHITE_AUTO])
        camera.values[WHITE_AUTO] = 0
        control.reset()
        assertEquals(1, camera.values[WHITE_AUTO])
    }

    /** A V4L2 camera in memory with [offered] controls. */
    private class FakeV4l2(vararg offered: Pair<Int, V4l2Control>) : V4l2Controls {
        /** The controls the camera has. */
        val controls = mapOf(*offered)

        /** What each control holds. */
        val values = mutableMapOf<Int, Int>()

        /**
         * The exposure time last set by hand, which a camera switched to manual exposure puts
         * back, as UVC cameras do.
         */
        var manualTime = 0

        override fun query(id: Int): V4l2Control? = controls[id]

        override fun get(id: Int): Int = values[id] ?: 0

        /** The controls the camera refuses to set, as one busy elsewhere does. */
        val refused = mutableSetOf<Int>()

        override fun set(id: Int, value: Int) {
            check(id in controls) { "no control $id" }
            if (id in refused) throw ControlException(ControlFailure.Unsupported)
            values[id] = value
            if (id == EXPOSURE_AUTO && value == V4L2_EXPOSURE_MANUAL) values[EXPOSURE_TIME] = manualTime
            if (id == EXPOSURE_TIME) manualTime = value
        }
    }

    private companion object {
        const val ZOOM = V4L2_CID_ZOOM_ABSOLUTE
        const val BIAS = V4L2_CID_AUTO_EXPOSURE_BIAS
        const val LOCK = V4L2_CID_3A_LOCK
        const val FOCUS_AUTO = V4L2_CID_FOCUS_AUTO
        const val EXPOSURE_AUTO = V4L2_CID_EXPOSURE_AUTO
        const val EXPOSURE_TIME = V4L2_CID_EXPOSURE_ABSOLUTE
        const val LED = V4L2_CID_FLASH_LED_MODE
        const val ISO = V4L2_CID_ISO_SENSITIVITY
        const val FOCUS = V4L2_CID_FOCUS_ABSOLUTE
        const val WHITE_AUTO = V4L2_CID_AUTO_WHITE_BALANCE
        const val WHITE = V4L2_CID_WHITE_BALANCE_TEMPERATURE
        const val GAIN = V4L2_CID_GAIN
        const val AUTOGAIN = V4L2_CID_AUTOGAIN

        /** Capabilities with none of the controls, for [withV4l2Controls] to fill in. */
        val NONE = CameraCapabilities(
            photo = Capability.NotImplemented,
            video = Capability.NotImplemented,
            audio = Capability.NotImplemented,
            zoomRatio = Capability.NotImplemented,
            exposureCompensation = Capability.NotImplemented,
        )
    }
}
