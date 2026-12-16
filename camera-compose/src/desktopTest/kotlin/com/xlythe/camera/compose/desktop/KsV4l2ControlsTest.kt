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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A Windows camera's DirectShow properties behind V4L2's IDs, over a camera in memory. */
class KsV4l2ControlsTest {
    @Test
    fun anExposureIsTheNearestPowerOfTwoSeconds() = runTest {
        val camera = FakeProperties()
        val controls = KsV4l2Controls(camera)
        val control = V4l2CameraControl(controls)

        assertEquals(
            Capability.Supported(SupportedRange(0.0005f..0.5f, 0.0001f)),
            NONE.withV4l2Controls(controls).exposureTime)
        assertEquals(ManualExposure(null, 0.0313f), control.setManualExposure(null, 1 / 30f))
        assertEquals(-5 to false, camera.values[EXPOSURE])
        assertEquals(ManualExposure(null, null), control.setManualExposure(null, null))
        assertEquals(-5 to true, camera.values[EXPOSURE])
    }

    /**
     * A Windows camera has no exposure bias, so a bracket steps its exposure by hand from what it
     * metered, a power of two seconds a stop, then its gain past the exposure's limit, and gives
     * both back to the camera.
     */
    @Test
    fun aBracketStepsAWindowsCamerasExposureAndGain() = runTest {
        val camera = FakeProperties()
        val controls = KsV4l2Controls(camera)
        val photos = NONE.copy(photo = Capability.Supported(Unit))
        val span = log2(5000f / 5)
        assertEquals(
            Capability.Supported(SupportedRange(-span..span, 0f)),
            photos.withV4l2Controls(controls).exposureBracket)

        val steps = V4l2CameraControl(controls).exposureSteps()
        steps.step(-2f)
        assertEquals(-8 to false, camera.values[EXPOSURE])
        assertEquals(32 to true, camera.values[GAIN], "the gain is left to the camera")
        steps.step(6f)
        assertEquals(-1 to false, camera.values[EXPOSURE])
        assertEquals(64 to false, camera.values[GAIN])
        steps.finish(0f)
        assertEquals(-6 to true, camera.values[EXPOSURE])
        assertEquals(32 to true, camera.values[GAIN])
    }

    @Test
    fun theExposureModesAreItsAutomaticFlagAsV4l2sMenu() {
        val camera = FakeProperties()
        val controls = KsV4l2Controls(camera)

        assertEquals(
            setOf(V4L2_EXPOSURE_AUTO, V4L2_EXPOSURE_MANUAL),
            controls.query(V4L2_CID_EXPOSURE_AUTO)?.menu)
        assertEquals(V4L2_EXPOSURE_AUTO, controls.get(V4L2_CID_EXPOSURE_AUTO))
        controls.set(V4L2_CID_EXPOSURE_AUTO, V4L2_EXPOSURE_MANUAL)
        assertEquals(-6 to false, camera.values[EXPOSURE], "held where it was")
    }

    @Test
    fun focusAndWhiteBalanceKeepTheirValuesAndFlags() = runTest {
        val camera = FakeProperties()
        val controls = KsV4l2Controls(camera)
        val control = V4l2CameraControl(controls)
        val capabilities = NONE.withV4l2Controls(controls)

        assertEquals(Capability.Unsupported, capabilities.iso)
        assertEquals(
            Capability.Supported(FocusDistances(SupportedRange(0f..1f, 0.02f), calibrated = false)),
            capabilities.focusDistance)
        assertEquals(
            Capability.Supported(SupportedRange(2800f..6500f, 10f)), capabilities.colorTemperature)

        assertEquals(0.4f, control.setFocusDistance(0.405f))
        assertEquals(100 to false, camera.values[FOCUS])
        assertEquals(5000f, control.setColorTemperature(5000f))
        assertEquals(5000 to false, camera.values[WHITE_BALANCE])

        control.reset()
        assertEquals(true, camera.values.getValue(FOCUS).second)
        assertEquals(true, camera.values.getValue(WHITE_BALANCE).second)
        assertEquals(true, camera.values.getValue(EXPOSURE).second)
    }

    @Test
    fun aCameraWithoutThePropertiesHasNone() {
        val controls = KsV4l2Controls(FakeProperties(ranges = emptyMap()))
        val capabilities = NONE.withV4l2Controls(controls)

        assertEquals(Capability.Unsupported, capabilities.exposureTime)
        assertEquals(Capability.Unsupported, capabilities.focusDistance)
        assertEquals(Capability.Unsupported, capabilities.colorTemperature)
        assertEquals(Capability.Unsupported, capabilities.zoomRatio)
        assertNull(controls.query(V4L2_CID_FOCUS_AUTO))
    }

    @Test
    fun aPropertyTheCameraRefusesIsntThere() {
        val controls = KsV4l2Controls(FakeProperties().apply { refused += FOCUS })

        assertNull(controls.query(V4L2_CID_FOCUS_ABSOLUTE))
        assertNull(controls.query(V4L2_CID_FOCUS_AUTO))
    }

    @Test
    fun closingTheControlsReleasesTheProperties() {
        val camera = FakeProperties()

        KsV4l2Controls(camera).close()

        assertTrue(camera.closed)
    }

    @Test
    fun aGuidIsLaidOutAsWindowsStoresIt() {
        assertEquals(
            "7033e1c6ac30d011a18c00a0c9118956",
            MediaFoundationProperties.guidBytes("c6e13370", "30ac", "11d0", "a18c00a0c9118956")
                .joinToString("") { "%02x".format(it) })
    }

    /** A camera's properties in memory, each by which interface it's in and its number. */
    private class FakeProperties(
        /** The properties the camera has, and their ranges. */
        val ranges: Map<Pair<Boolean, Int>, KsRange> = mapOf(
            EXPOSURE to KsRange(-11, -1, 1, auto = true, manual = true),
            FOCUS to KsRange(0, 250, 5, auto = true, manual = true),
            WHITE_BALANCE to KsRange(2800, 6500, 10, auto = true, manual = true),
            GAIN to KsRange(0, 255, 1, auto = true, manual = true),
        ),
    ) : KsProperties, AutoCloseable {
        /** Each property's value and whether it's automatic. */
        val values = mutableMapOf(
            EXPOSURE to (-6 to true), FOCUS to (0 to true), WHITE_BALANCE to (4600 to true),
            GAIN to (32 to true))

        /** The properties the camera refuses, as one busy elsewhere does. */
        val refused = mutableSetOf<Pair<Boolean, Int>>()

        /** Whether the properties were released. */
        var closed = false

        override fun range(procAmp: Boolean, property: Int): KsRange? {
            if ((procAmp to property) in refused) throw ControlException(ControlFailure.Unsupported)
            return ranges[procAmp to property]
        }

        override fun get(procAmp: Boolean, property: Int): Pair<Int, Boolean> =
            values.getValue(procAmp to property)

        override fun set(procAmp: Boolean, property: Int, value: Int, auto: Boolean) {
            val range = ranges.getValue(procAmp to property)
            assertTrue(value in range.minimum..range.maximum, "$value out of range")
            values[procAmp to property] = value to auto
        }

        override fun close() {
            closed = true
        }
    }

    private companion object {
        /** CameraControl_Exposure. */
        val EXPOSURE = false to 4

        /** CameraControl_Focus. */
        val FOCUS = false to 6

        /** VideoProcAmp_WhiteBalance. */
        val WHITE_BALANCE = true to 7

        /** VideoProcAmp_Gain. */
        val GAIN = true to 9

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
