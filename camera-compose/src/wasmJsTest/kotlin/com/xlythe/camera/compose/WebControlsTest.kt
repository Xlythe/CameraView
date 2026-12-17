package com.xlythe.camera.compose

import com.xlythe.camera.compose.web.ControlRange
import com.xlythe.camera.compose.web.WebControls
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a track's capabilities, as browsers list them, make of a camera's. */
class WebControlsTest {
    /** The capabilities a camera opens with before its controls are read. */
    private val opened = CameraCapabilities(
        photo = Capability.Supported(Unit),
        video = Capability.Supported(Unit),
        audio = Capability.Supported(Unit),
        zoomRatio = Capability.NotImplemented,
        exposureCompensation = Capability.NotImplemented,
    )

    /** A phone's back camera, as Chrome on Android lists it, has every control. */
    @Test
    fun aPhonesCameraHasEachControl() {
        val phone = WebControls(
            zoom = ControlRange(1.0, 8.0, 0.1),
            compensation = ControlRange(-2.0, 2.0, 1.0 / 6),
            iso = ControlRange(50.0, 3200.0, 1.0),
            exposureTime = ControlRange(1.0, 10_000.0, 1.0),
            focusDistance = ControlRange(0.1, 10.0, 0.01),
            colorTemperature = ControlRange(2850.0, 7000.0, 50.0),
            torch = true,
            focusModes = setOf("manual", "single-shot", "continuous"),
            exposureModes = setOf("manual", "single-shot", "continuous"),
            whiteBalanceModes = setOf("manual", "continuous"),
            points = true,
        ).applyTo(opened)
        assertEquals(Capability.Supported(SupportedRange(1f..8f, 0.1f)), phone.zoomRatio)
        assertEquals(Capability.Supported(SupportedRange(-2f..2f, (1.0 / 6).toFloat())), phone.exposureCompensation)
        assertEquals(Capability.Supported(SupportedRange(50f..3200f, 1f)), phone.iso)
        // 100 µs to a second.
        assertEquals(Capability.Supported(SupportedRange(1e-4f..1f, 1e-4f)), phone.exposureTime)
        // 10 m to 10 cm, as diopters.
        assertEquals(
            Capability.Supported(FocusDistances(SupportedRange(0.1f..10f, 0f), calibrated = true)),
            phone.focusDistance)
        assertEquals(Capability.Supported(SupportedRange(2850f..7000f, 50f)), phone.colorTemperature)
        for (it in listOf(phone.torch, phone.focusPoint, phone.meteringPoint, phone.focusLock, phone.exposureLock)) {
            assertEquals(Capability.Supported(Unit), it)
        }
    }

    /** A webcam's zoom in its own units is a ratio over its widest, as UVC's is. */
    @Test
    fun aWebcamsZoomIsARatioOverItsWidest() {
        val webcam = WebControls(zoom = ControlRange(100.0, 500.0, 1.0)).applyTo(opened)
        assertEquals(Capability.Supported(SupportedRange(1f..5f, 0.01f)), webcam.zoomRatio)
        assertEquals(300.0, ControlRange(100.0, 500.0, 1.0).fit(299.6))
        assertEquals(500.0, ControlRange(100.0, 500.0, 50.0).fit(900.0))
    }

    /** A track that lists nothing, as Firefox's do, has every control unsupported. */
    @Test
    fun aTrackWithNoControlsHasNone() {
        val none = WebControls().applyTo(opened)
        for (it in listOf(
            none.zoomRatio, none.exposureCompensation, none.focusPoint, none.meteringPoint, none.focusLock,
            none.exposureLock, none.torch, none.iso, none.exposureTime, none.focusDistance, none.colorTemperature,
        )) {
            assertEquals(Capability.Unsupported, it)
        }
    }

    /** Modes alone, without a point of interest or a range, set nothing they'd need. */
    @Test
    fun modesWithoutTheirValuesAreUnsupported() {
        val modes = WebControls(
            focusModes = setOf("manual", "continuous"),
            exposureModes = setOf("manual", "continuous"),
            whiteBalanceModes = setOf("manual", "continuous"),
        ).applyTo(opened)
        assertEquals(Capability.Unsupported, modes.focusPoint)
        assertEquals(Capability.Unsupported, modes.exposureLock)
        assertEquals(Capability.Unsupported, modes.focusDistance)
        assertEquals(Capability.Unsupported, modes.colorTemperature)
        // A manual focus holds the lens where it is.
        assertEquals(Capability.Supported(Unit), modes.focusLock)
    }
}
