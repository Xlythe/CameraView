package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.RggbChannelVector;
import android.util.Range;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.EnumSet;

/**
 * White balance on the Camera2 backend: a preset as auto white balance's own mode, a colour
 * temperature as gains and a transform from the sensor's calibration or through the camera's own
 * CCT mode, and none of it asked of a camera that can't.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class WhiteBalanceCamera2Test {
    /** CIE XYZ with a D65 white to linear sRGB, as a sensor's ColorMatrix. */
    private static final int[] XYZ_TO_SRGB = {
            32405, 10000, -15371, 10000, -4985, 10000,
            -9693, 10000, 18760, 10000, 416, 10000,
            556, 10000, -2040, 10000, 10572, 10000,
    };

    /** Linear sRGB to CIE XYZ with a D50 white, as a sensor's ForwardMatrix. */
    private static final int[] SRGB_TO_XYZ_D50 = {
            4361, 10000, 3851, 10000, 1431, 10000,
            2225, 10000, 7169, 10000, 606, 10000,
            139, 10000, 971, 10000, 7142, 10000,
    };

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES, new int[] {
                        CameraMetadata.CONTROL_AWB_MODE_OFF,
                        CameraMetadata.CONTROL_AWB_MODE_AUTO,
                        CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
                        CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT});
        giveTheCameraACalibration(true);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    /** The presets are the camera's own once it opens, and only auto before. */
    @Test
    public void thePresetsAreTheCamerasOwn() {
        assertEquals(EnumSet.of(CameraView.WhiteBalance.AUTO), module.getSupportedWhiteBalances());
        open();
        assertEquals(EnumSet.of(CameraView.WhiteBalance.AUTO, CameraView.WhiteBalance.DAYLIGHT,
                CameraView.WhiteBalance.TUNGSTEN), module.getSupportedWhiteBalances());
    }

    /** A preset asked for before the camera opens is on its first request. */
    @Test
    public void aPresetReachesTheRequest() {
        module.setWhiteBalance(CameraView.WhiteBalance.TUNGSTEN);
        open();
        assertEquals(Integer.valueOf(CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT),
                repeating().get(CaptureRequest.CONTROL_AWB_MODE));

        module.setWhiteBalance(CameraView.WhiteBalance.AUTO);
        FakeCamera2.idleMainLooper();
        assertNull(repeating().get(CaptureRequest.CONTROL_AWB_MODE));
    }

    /** A preset the camera lacks is kept, and the camera balances white itself. */
    @Test
    public void aPresetTheCameraLacksIsKeptButNotAsked() {
        open();
        module.setWhiteBalance(CameraView.WhiteBalance.SHADE);
        FakeCamera2.idleMainLooper();
        assertEquals(CameraView.WhiteBalance.SHADE, module.getWhiteBalance());
        assertNull(repeating().get(CaptureRequest.CONTROL_AWB_MODE));
    }

    /**
     * A colour temperature turns auto white balance off for gains and a transform of its own,
     * and warmer light gets more blue.
     */
    @Test
    public void aColorTemperatureIsAskedForAsGains() {
        open();
        module.setColorTemperature(3000);
        FakeCamera2.idleMainLooper();
        CaptureRequest warm = repeating();
        assertEquals(Integer.valueOf(CameraMetadata.CONTROL_AWB_MODE_OFF),
                warm.get(CaptureRequest.CONTROL_AWB_MODE));
        assertEquals(Integer.valueOf(CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX),
                warm.get(CaptureRequest.COLOR_CORRECTION_MODE));
        assertNotNull(warm.get(CaptureRequest.COLOR_CORRECTION_TRANSFORM));
        RggbChannelVector warmGains = warm.get(CaptureRequest.COLOR_CORRECTION_GAINS);
        assertNotNull(warmGains);
        assertEquals(1f, warmGains.getGreenEven(), 0f);

        module.setColorTemperature(7000);
        FakeCamera2.idleMainLooper();
        RggbChannelVector coolGains = repeating().get(CaptureRequest.COLOR_CORRECTION_GAINS);
        assertNotNull(coolGains);
        assertTrue("warm light needs more blue",
                warmGains.getBlue() / warmGains.getRed() > coolGains.getBlue() / coolGains.getRed());
    }

    /** A colour temperature takes the place of the preset, and gives it back at auto. */
    @Test
    public void backToAutoThePresetReturns() {
        module.setWhiteBalance(CameraView.WhiteBalance.DAYLIGHT);
        module.setColorTemperature(4000);
        open();
        assertEquals(Integer.valueOf(CameraMetadata.CONTROL_AWB_MODE_OFF),
                repeating().get(CaptureRequest.CONTROL_AWB_MODE));

        module.setColorTemperature(CameraView.COLOR_TEMPERATURE_AUTO);
        FakeCamera2.idleMainLooper();
        assertEquals(Integer.valueOf(CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT),
                repeating().get(CaptureRequest.CONTROL_AWB_MODE));
        assertNull(repeating().get(CaptureRequest.COLOR_CORRECTION_GAINS));
    }

    /** Worked out from the calibration, colour temperatures run from 2000 K to 10000 K. */
    @Test
    public void theCalibrationGivesARange() {
        assertFalse(module.isColorTemperatureSupported());
        open();
        assertTrue(module.isColorTemperatureSupported());
        assertEquals(2000, module.getMinColorTemperature());
        assertEquals(10000, module.getMaxColorTemperature());
    }

    /** A camera that takes no gains of the app's can't be told a temperature, and isn't. */
    @Test
    public void withoutManualPostProcessingNoTemperature() {
        giveTheCameraACalibration(false);
        open();
        assertFalse(module.isColorTemperatureSupported());
        assertEquals(0, module.getMinColorTemperature());
        assertEquals(0, module.getMaxColorTemperature());

        module.setColorTemperature(3000);
        FakeCamera2.idleMainLooper();
        assertNotEquals(Integer.valueOf(CameraMetadata.CONTROL_AWB_MODE_OFF),
                repeating().get(CaptureRequest.CONTROL_AWB_MODE));
        assertEquals("the request is kept", 3000, module.getColorTemperature());
    }

    /**
     * A camera with its own CCT mode is asked for the temperature and tint, held to its range,
     * rather than for gains.
     */
    @Test
    @Config(sdk = 37)
    public void aCameraWithCctModeIsToldTheTemperature() {
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_MODES, new int[] {
                        CameraMetadata.COLOR_CORRECTION_MODE_FAST,
                        CameraMetadata.COLOR_CORRECTION_MODE_HIGH_QUALITY,
                        CameraMetadata.COLOR_CORRECTION_MODE_CCT});
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.COLOR_CORRECTION_COLOR_TEMPERATURE_RANGE,
                new Range<>(2500, 9000));
        open();
        assertEquals(2500, module.getMinColorTemperature());
        assertEquals(9000, module.getMaxColorTemperature());

        module.setColorTemperature(12000);
        module.setColorTint(80);
        FakeCamera2.idleMainLooper();
        CaptureRequest repeating = repeating();
        assertEquals(Integer.valueOf(CameraMetadata.CONTROL_AWB_MODE_OFF),
                repeating.get(CaptureRequest.CONTROL_AWB_MODE));
        assertEquals(Integer.valueOf(CameraMetadata.COLOR_CORRECTION_MODE_CCT),
                repeating.get(CaptureRequest.COLOR_CORRECTION_MODE));
        assertEquals(Integer.valueOf(9000),
                repeating.get(CaptureRequest.COLOR_CORRECTION_COLOR_TEMPERATURE));
        assertEquals(Integer.valueOf(50), repeating.get(CaptureRequest.COLOR_CORRECTION_COLOR_TINT));
        assertNull(repeating.get(CaptureRequest.COLOR_CORRECTION_GAINS));
        assertEquals("the tint is held to its range", 50, module.getColorTint());
    }

    /** Gives the back camera a sensor that is linear sRGB, calibrated under D65. */
    private void giveTheCameraACalibration(boolean manualPostProcessing) {
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, manualPostProcessing
                        ? new int[] {
                                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE,
                                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING}
                        : new int[] {
                                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE});
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_COLOR_TRANSFORM1, new ColorSpaceTransform(XYZ_TO_SRGB));
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_FORWARD_MATRIX1,
                new ColorSpaceTransform(SRGB_TO_XYZ_D50));
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1,
                CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65);
    }

    private void open() {
        module.open();
        FakeCamera2.idleMainLooper();
    }

    private static CaptureRequest repeating() {
        CaptureRequest request = ShadowCallbackCameraCaptureSession.getLastRepeatingRequest();
        assertNotNull("expected a repeating request", request);
        return request;
    }
}
