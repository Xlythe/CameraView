package com.xlythe.camera.compose.desktop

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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A UVC camera's controls behind V4L2's IDs, over a USB camera in memory. */
class UvcControlsTest {
    @Test
    fun theLayoutComesFromTheVideoControlInterfaceAlone() {
        val layout = assertNotNull(UvcLayout.of(WEBCAM))

        assertEquals(0, layout.interfaceNumber)
        assertEquals(TERMINAL, layout.cameraTerminal)
        assertEquals(0x02002AL, layout.terminalControls)
        assertEquals(UNIT, layout.processingUnit)
        assertEquals(0x1240L, layout.unitControls)
    }

    @Test
    fun aStreamingFrameIsntTakenForAProcessingUnit() {
        val layout = assertNotNull(
            UvcLayout.of(
                configuration(
                    interfaceDescriptor(0, cls = 0x0E, subclass = 0x01), HEADER, CAMERA_TERMINAL,
                    interfaceDescriptor(1, cls = 0x0E, subclass = 0x02), FRAME)))

        assertEquals(TERMINAL, layout.cameraTerminal)
        assertNull(layout.processingUnit)
    }

    @Test
    fun aUsbDeviceThatIsntACameraHasNoLayout() {
        assertNull(UvcLayout.of(configuration(interfaceDescriptor(0, cls = 0x03, subclass = 0x01))))
        assertNull(UvcLayout.of(byteArrayOf(9, 2, 9)))
    }

    @Test
    fun theExposureModesAreUvcsBitmapAsV4l2sMenu() {
        val camera = FakeUvcCamera()
        val controls = UvcV4l2Controls(camera, UvcLayout.of(WEBCAM)!!)

        val modes = assertNotNull(controls.query(V4L2_CID_EXPOSURE_AUTO))
        assertEquals(setOf(V4L2_EXPOSURE_MANUAL, V4L2_EXPOSURE_APERTURE_PRIORITY), modes.menu)
        assertEquals(V4L2_EXPOSURE_APERTURE_PRIORITY, controls.get(V4L2_CID_EXPOSURE_AUTO))
        controls.set(V4L2_CID_EXPOSURE_AUTO, V4L2_EXPOSURE_MANUAL)
        assertEquals(1, camera.current(AE_MODE))
    }

    @Test
    fun aRangeIsTheCamerasMinimumMaximumAndStep() {
        val controls = UvcV4l2Controls(FakeUvcCamera(), UvcLayout.of(WEBCAM)!!)

        assertEquals(V4l2Control(3, 2047, 1), controls.query(V4L2_CID_EXPOSURE_ABSOLUTE))
        assertEquals(V4l2Control(0, 250, 5), controls.query(V4L2_CID_FOCUS_ABSOLUTE))
        assertEquals(V4l2Control(2000, 6500, 10), controls.query(V4L2_CID_WHITE_BALANCE_TEMPERATURE))
        assertEquals(V4l2Control(0, 1, 1), controls.query(V4L2_CID_FOCUS_AUTO))
        assertEquals(V4l2Control(0, 1, 1), controls.query(V4L2_CID_AUTO_WHITE_BALANCE))
    }

    @Test
    fun aControlTheCameraDoesntListIsntThere() {
        val camera = FakeUvcCamera()
        val controls = UvcV4l2Controls(camera, UvcLayout.of(WEBCAM)!!)

        // The webcam lists no zoom, and UVC has no ISO, 3A lock or LED.
        assertNull(controls.query(V4L2_CID_ZOOM_ABSOLUTE))
        assertNull(controls.query(V4L2_CID_ISO_SENSITIVITY))
        assertNull(controls.query(V4L2_CID_3A_LOCK))
        assertNull(controls.query(V4L2_CID_FLASH_LED_MODE))
        assertTrue(camera.requests.isEmpty(), "asked the camera nothing")
    }

    @Test
    fun aControlWhoseRangeTheCameraRefusesIsntThere() {
        val camera = FakeUvcCamera().apply { stalls += WB_TEMPERATURE }
        val controls = UvcV4l2Controls(camera, UvcLayout.of(WEBCAM)!!)

        assertNull(controls.query(V4L2_CID_WHITE_BALANCE_TEMPERATURE))
    }

    @Test
    fun aSetIsUvcsSetCurOnTheUnitAndInterface() {
        val camera = FakeUvcCamera()
        val controls = UvcV4l2Controls(camera, UvcLayout.of(WEBCAM)!!)

        controls.set(V4L2_CID_EXPOSURE_ABSOLUTE, 333)

        val request = camera.requests.last()
        assertEquals(0x21, request.requestType)
        assertEquals(0x01, request.request)
        assertEquals(0x0400, request.value)
        assertEquals(TERMINAL shl 8, request.index)
        assertEquals(listOf(0x4D, 0x01, 0, 0), request.data)
    }

    @Test
    fun theSharedControlsDriveAUvcCamera() = runTest {
        val camera = FakeUvcCamera()
        val controls = UvcV4l2Controls(camera, UvcLayout.of(WEBCAM)!!)
        val control = V4l2CameraControl(controls)
        val capabilities = NONE.withV4l2Controls(controls)

        assertEquals(Capability.Unsupported, capabilities.iso)
        assertEquals(
            Capability.Supported(SupportedRange(0.0003f..0.2047f, 0.0001f)),
            capabilities.exposureTime)
        assertEquals(
            Capability.Supported(FocusDistances(SupportedRange(0f..1f, 0.02f), calibrated = false)),
            capabilities.focusDistance)
        assertEquals(
            Capability.Supported(SupportedRange(2000f..6500f, 10f)), capabilities.colorTemperature)

        assertEquals(ManualExposure(null, 0.0333f), control.setManualExposure(null, 1 / 30f))
        assertEquals(1, camera.current(AE_MODE), "manual")
        assertEquals(333, camera.current(EXPOSURE_TIME))
        assertEquals(0.4f, control.setFocusDistance(0.405f))
        assertEquals(0, camera.current(FOCUS_AUTO))
        assertEquals(100, camera.current(FOCUS))
        assertEquals(5000f, control.setColorTemperature(5000f))
        assertEquals(0, camera.current(WB_AUTO))
        assertEquals(5000, camera.current(WB_TEMPERATURE))

        control.reset()
        assertEquals(8, camera.current(AE_MODE), "aperture priority")
        assertEquals(1, camera.current(FOCUS_AUTO))
        assertEquals(1, camera.current(WB_AUTO))
    }

    /**
     * A UVC webcam has no exposure bias, so a bracket steps its exposure time by hand from what
     * it metered, then its gain past the time's limit, and gives it back aperture priority.
     */
    @Test
    fun aBracketStepsAUvcCamerasTimeAndGain() = runTest {
        val camera = FakeUvcCamera()
        val controls = UvcV4l2Controls(camera, UvcLayout.of(WEBCAM)!!)
        val photos = NONE.copy(photo = Capability.Supported(Unit))
        val span = log2(2047f / 3)
        assertEquals(
            Capability.Supported(SupportedRange(-span..span, 0f)),
            photos.withV4l2Controls(controls).exposureBracket)

        val steps = V4l2CameraControl(controls).exposureSteps()
        steps.step(-1f)
        assertEquals(1 to 78, camera.current(AE_MODE) to camera.current(EXPOSURE_TIME))
        steps.step(4f)
        assertEquals(2047 to 78, camera.current(EXPOSURE_TIME) to camera.current(GAIN))
        steps.finish(0f)
        assertEquals(8, camera.current(AE_MODE), "aperture priority")
        assertEquals(156 to 64, camera.current(EXPOSURE_TIME) to camera.current(GAIN))
    }

    @Test
    fun closingTheControlsLetsGoOfTheCamera() {
        val camera = FakeUvcCamera()

        UvcV4l2Controls(camera, UvcLayout.of(WEBCAM)!!).close()

        assertTrue(camera.closed)
    }

    /** One request the camera was sent. */
    private data class Request(
        /** bmRequestType. */
        val requestType: Int,
        /** bRequest. */
        val request: Int,
        /** wValue. */
        val value: Int,
        /** wIndex. */
        val index: Int,
        /** The bytes, after the request. */
        val data: List<Int>,
    )

    /** One of the camera's controls: its unit, selector, size and values. */
    private data class Control(
        /** The unit it's in. */
        val unit: Int,
        /** Its selector. */
        val selector: Int,
        /** How many bytes it takes. */
        val size: Int,
        /** GET_MIN. */
        val minimum: Int,
        /** GET_MAX. */
        val maximum: Int,
        /** GET_RES. */
        val resolution: Int,
    )

    /** The webcam [WEBCAM] describes, in memory. */
    private class FakeUvcCamera : UvcDevice, AutoCloseable {
        override val configuration = WEBCAM

        /** Every request, in order. */
        val requests = mutableListOf<Request>()

        /** What each control holds. */
        private val values = mutableMapOf(
            AE_MODE to 8, EXPOSURE_TIME to 156, FOCUS to 0, FOCUS_AUTO to 1,
            WB_TEMPERATURE to 4600, WB_AUTO to 1, GAIN to 64)

        /** The controls the camera stalls every request to, as a busy one does. */
        val stalls = mutableSetOf<Control>()

        /** Whether the camera was let go of. */
        var closed = false

        /** What [control] holds. */
        fun current(control: Control): Int = values.getValue(control)

        override fun request(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray): Int {
            assertEquals(0, index and 0xFF, "the VideoControl interface")
            val control = CONTROLS.single { it.unit == index shr 8 && it.selector == value shr 8 }
            assertEquals(control.size, data.size)
            if (control in stalls) throw ControlException(ControlFailure.Unsupported)
            if (requestType == 0x21) {
                assertEquals(0x01, request)
                var raw = 0
                for (i in data.indices) raw = raw or ((data[i].toInt() and 0xFF) shl (8 * i))
                values[control] = raw
            } else {
                assertEquals(0xA1, requestType)
                val answer = when (request) {
                    0x81 -> values.getValue(control)
                    0x82 -> control.minimum
                    0x83 -> control.maximum
                    0x84 -> control.resolution
                    else -> error("request $request")
                }
                for (i in data.indices) data[i] = (answer ushr (8 * i)).toByte()
            }
            requests += Request(requestType, request, value, index, data.map { it.toInt() and 0xFF })
            return data.size
        }

        override fun close() {
            closed = true
        }
    }

    private companion object {
        /** The camera terminal's ID. */
        const val TERMINAL = 1

        /** The processing unit's ID. */
        const val UNIT = 2

        /** The exposure mode, whose GET_RES lists manual and aperture priority. */
        val AE_MODE = Control(TERMINAL, 0x02, 1, 0, 0, 0x09)

        /** The exposure time, in 100 µs. */
        val EXPOSURE_TIME = Control(TERMINAL, 0x04, 4, 3, 2047, 1)

        /** The focus. */
        val FOCUS = Control(TERMINAL, 0x06, 2, 0, 250, 5)

        /** Whether it focuses by itself. */
        val FOCUS_AUTO = Control(TERMINAL, 0x08, 1, 0, 1, 1)

        /** The white balance, in kelvin. */
        val WB_TEMPERATURE = Control(UNIT, 0x0A, 2, 2000, 6500, 10)

        /** Whether it balances white by itself. */
        val WB_AUTO = Control(UNIT, 0x0B, 1, 0, 1, 1)

        /** The sensor's gain. */
        val GAIN = Control(UNIT, 0x04, 2, 0, 255, 1)

        /** Every control the camera has. */
        val CONTROLS =
            listOf(AE_MODE, EXPOSURE_TIME, FOCUS, FOCUS_AUTO, WB_TEMPERATURE, WB_AUTO, GAIN)

        /**
         * A webcam's configuration: an interface association, the VideoControl interface with a
         * camera terminal (exposure mode, exposure time, focus and auto focus), a processing unit
         * (white balance, its automatic, and gain) and an output terminal, then a streaming interface
         * whose frame descriptor shares the processing unit's subtype.
         */
        val WEBCAM by lazy {
            configuration(
                bytes(8, 0x0B, 0, 2, 0x0E, 3, 0, 0),
                interfaceDescriptor(0, cls = 0x0E, subclass = 0x01),
                HEADER,
                CAMERA_TERMINAL,
                bytes(11, 0x24, 0x05, UNIT, TERMINAL, 0, 0, 2, 0x40, 0x12, 0),
                bytes(9, 0x24, 0x03, 3, 0x01, 0x01, 0, UNIT, 0),
                bytes(7, 0x05, 0x83, 0x03, 0x10, 0x00, 6),
                interfaceDescriptor(1, cls = 0x0E, subclass = 0x02),
                FRAME,
            )
        }

        /** The VideoControl interface's header. */
        val HEADER = bytes(13, 0x24, 0x01, 0x00, 0x01, 0x33, 0x00, 0, 0x6C, 0xDC, 0x02, 1, 1)

        /** The camera terminal, with exposure mode and time, focus and auto focus. */
        val CAMERA_TERMINAL =
            bytes(18, 0x24, 0x02, TERMINAL, 0x01, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 3, 0x2A, 0x00, 0x02)

        /** An uncompressed 1280x720 frame, whose subtype is a processing unit's. */
        val FRAME = bytes(30, 0x24, 0x05, 1, 0, 0x00, 0x05, 0xD0, 0x02) + ByteArray(21)

        /** Capabilities with none of the controls, for [withV4l2Controls] to fill in. */
        val NONE = CameraCapabilities(
            photo = Capability.NotImplemented,
            video = Capability.NotImplemented,
            audio = Capability.NotImplemented,
            zoomRatio = Capability.NotImplemented,
            exposureCompensation = Capability.NotImplemented,
        )

        /** An interface descriptor for interface [number] of class [cls] and [subclass]. */
        fun interfaceDescriptor(number: Int, cls: Int, subclass: Int) =
            bytes(9, 0x04, number, 0, 1, cls, subclass, 0, 0)

        /** A configuration descriptor holding [descriptors]. */
        fun configuration(vararg descriptors: ByteArray): ByteArray {
            val body = descriptors.fold(ByteArray(0)) { all, it -> all + it }
            val total = 9 + body.size
            return bytes(9, 0x02, total and 0xFF, total shr 8, 2, 1, 0, 0x80, 0xFA) + body
        }

        /** [values] as bytes. */
        fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    }
}
