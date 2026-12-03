package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.util.Size;
import android.util.SizeF;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * A frame's lens calibration, worked out from what the camera says of its lens and of the frame:
 * the lens's intrinsics, its own or worked out from its focal length, mapped onto the frame's
 * pixels through its crop region, zoom ratio and shape, with the distortion it has left and the
 * lens's pose.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class FrameCalibrationTest {
    /** A 4032 by 3024 sensor whose corrected active array is 8 and 6 pixels in. */
    private static final Rect PRE_CORRECTION = new Rect(0, 0, 4032, 3024);

    /** The corrected active array, within the pre-correction one. */
    private static final Rect ACTIVE = new Rect(8, 6, 4024, 3018);

    /** A calibration with its optical centre in the middle of the pre-correction array. */
    private static final float[] INTRINSICS = {3000, 3000, 2016, 1512, 0};

    // ---------- The lens ----------

    @Test
    public void aCalibratedLensIsTakenAsTheCameraSaysIt() {
        Map<CameraCharacteristics.Key<?>, Object> values = calibrated();
        values.put(CameraCharacteristics.LENS_DISTORTION,
                new float[] {0.1f, -0.2f, 0.05f, 0.001f, -0.002f});
        values.put(CameraCharacteristics.LENS_POSE_ROTATION, new float[] {0, 0, 0, 1});
        values.put(CameraCharacteristics.LENS_POSE_TRANSLATION, new float[] {0.01f, 0.02f, 0});
        values.put(CameraCharacteristics.LENS_POSE_REFERENCE,
                CameraCharacteristics.LENS_POSE_REFERENCE_GYROSCOPE);

        FrameCalibration.Lens lens = FrameCalibration.lens(of(values));

        assertNotNull(lens);
        assertArrayEquals(INTRINSICS, lens.intrinsics, 0);
        assertArrayEquals(new float[] {0.1f, -0.2f, 0.05f, 0.001f, -0.002f}, lens.distortion, 0);
        assertArrayEquals(new float[] {0, 0, 0, 1}, lens.poseRotation, 0);
        assertArrayEquals(new float[] {0.01f, 0.02f, 0}, lens.poseTranslation, 0);
        assertEquals(8, lens.activeLeft);
        assertEquals(6, lens.activeTop);
        assertEquals(3000, lens.focalX(), 0);
    }

    @Test
    public void aLensMeasuredFromAnotherCameraHasNoPosition() {
        Map<CameraCharacteristics.Key<?>, Object> values = calibrated();
        values.put(CameraCharacteristics.LENS_POSE_TRANSLATION, new float[] {0.01f, 0.02f, 0});
        values.put(CameraCharacteristics.LENS_POSE_REFERENCE,
                CameraCharacteristics.LENS_POSE_REFERENCE_PRIMARY_CAMERA);

        assertNull(FrameCalibration.lens(of(values)).poseTranslation);
    }

    @Test
    public void anUncalibratedLensIsWorkedOutFromItsFocalLength() {
        Map<CameraCharacteristics.Key<?>, Object> values = new HashMap<>();
        values.put(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, new Rect(0, 0, 4000, 3000));
        values.put(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE, new Size(4000, 3000));
        values.put(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE, new SizeF(6.4f, 4.8f));
        values.put(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, new float[] {4.8f});

        FrameCalibration.Lens lens = FrameCalibration.lens(of(values));

        assertNotNull(lens);
        // 625 pixels to the millimetre, a 4.8 mm lens: 3000 pixels.
        assertArrayEquals(new float[] {3000, 3000, 2000, 1500, 0}, lens.intrinsics, 1e-2f);
        assertNull(lens.distortion);
        assertNull(lens.poseRotation);

        // Without its pixel array, the lens is taken to be the whole of it.
        values.remove(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        assertArrayEquals(new float[] {3000, 3000, 2000, 1500, 0},
                FrameCalibration.lens(of(values)).intrinsics, 1e-2f);
        values.remove(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        assertNull("nothing to place a ray by", FrameCalibration.lens(of(values)));
        assertNull(FrameCalibration.lens(of(new HashMap<>())));
    }

    @Test
    @Config(sdk = 26)
    public void beforeAndroid9TheLensIsTheActiveArrays() {
        Map<CameraCharacteristics.Key<?>, Object> values = new HashMap<>();
        values.put(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, ACTIVE);
        values.put(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE,
                PRE_CORRECTION);
        values.put(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE, new Size(4032, 3024));
        values.put(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE, new SizeF(6.048f, 4.536f));
        values.put(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, new float[] {4.5f});
        values.put(CameraCharacteristics.LENS_POSE_ROTATION, new float[] {0, 0, 0, 1});

        FrameCalibration.Lens lens = FrameCalibration.lens(of(values));

        assertNotNull(lens);
        // Measured on the active array, from its corner, whatever its offset.
        assertArrayEquals(new float[] {3000, 3000, 2008, 1506, 0}, lens.intrinsics, 1e-2f);
        assertEquals(0, lens.activeLeft);
        assertNull("no distortion before Android 9", lens.distortion);
        assertArrayEquals(new float[] {0, 0, 0, 1}, lens.poseRotation, 0);
        assertNull("measured from the main camera", lens.poseTranslation);
    }

    // ---------- The frame ----------

    @Test
    public void aWholeSensorFrameIsCroppedToItsShape() {
        FrameCalibration.Lens lens = FrameCalibration.lens(of(calibrated()));
        FrameCalibration.Frame frame = frame(PRE_CORRECTION, 1, false);

        LensCalibration calibration = FrameCalibration.calibrate(lens, frame, 1920, 1080);

        // 1920 pixels across 4032: the 16:9 frame shows 2268 rows from row 378.
        float scale = 1920f / 4032;
        assertArrayEquals(new float[] {3000 * scale, 3000 * scale, 960, 540, 0},
                calibration.getIntrinsics(), 1e-2f);
    }

    @Test
    public void aZoomedFrameHasALongerFocalLength() {
        FrameCalibration.Lens lens = FrameCalibration.lens(of(calibrated()));

        LensCalibration ratio = FrameCalibration.calibrate(lens,
                frame(PRE_CORRECTION, 2, false), 1920, 1080);
        LensCalibration crop = FrameCalibration.calibrate(lens,
                frame(new Rect(1008, 756, 3024, 2268), 1, false), 1920, 1080);

        float scale = 1920f / 2016;
        assertArrayEquals(new float[] {3000 * scale, 3000 * scale, 960, 540, 0},
                ratio.getIntrinsics(), 1e-2f);
        assertArrayEquals("a crop region zooms as a zoom ratio does", ratio.getIntrinsics(),
                crop.getIntrinsics(), 1e-2f);
    }

    @Test
    public void aFrameCutFromOneCornerHasItsCentreElsewhere() {
        FrameCalibration.Lens lens = FrameCalibration.lens(of(calibrated()));

        LensCalibration calibration = FrameCalibration.calibrate(lens,
                frame(new Rect(0, 0, 2016, 1512), 1, false), 1008, 756);

        // Half the size: the lens's centre is the frame's bottom right corner.
        assertArrayEquals(new float[] {1500, 1500, 1008, 756, 0}, calibration.getIntrinsics(),
                1e-2f);
    }

    @Test
    public void aCorrectedFrameHasNoDistortionLeftAndSitsInTheActiveArray() {
        Map<CameraCharacteristics.Key<?>, Object> values = calibrated();
        values.put(CameraCharacteristics.LENS_DISTORTION, new float[] {0.1f, 0, 0, 0, 0});
        FrameCalibration.Lens lens = FrameCalibration.lens(of(values));

        LensCalibration corrected = FrameCalibration.calibrate(lens,
                frame(new Rect(0, 0, 4016, 3012), 1, true), 4016, 3012);
        LensCalibration uncorrected = FrameCalibration.calibrate(lens,
                frame(PRE_CORRECTION, 1, false), 4032, 3024);

        assertArrayEquals(new float[] {3000, 3000, 2008, 1506, 0}, corrected.getIntrinsics(),
                1e-2f);
        assertArrayEquals(new float[5], corrected.getDistortion(), 0);
        assertArrayEquals(INTRINSICS, uncorrected.getIntrinsics(), 1e-2f);
        assertArrayEquals(new float[] {0.1f, 0, 0, 0, 0}, uncorrected.getDistortion(), 0);
        assertNull("the camera does not say", FrameCalibration.calibrate(
                FrameCalibration.lens(of(calibrated())), frame(PRE_CORRECTION, 1, false), 100,
                75).getDistortion());
    }

    @Test
    public void aResultIsReadIntoItsFrame() {
        TotalCaptureResult result = mock(TotalCaptureResult.class);
        when(result.get(CaptureResult.SENSOR_TIMESTAMP)).thenReturn(123_456_789L);
        when(result.get(CaptureResult.SCALER_CROP_REGION)).thenReturn(PRE_CORRECTION);
        when(result.get(CaptureResult.SENSOR_EXPOSURE_TIME)).thenReturn(8_000_000L);
        when(result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)).thenReturn(16_500_000L);
        when(result.get(CaptureResult.DISTORTION_CORRECTION_MODE)).thenReturn(
                CaptureResult.DISTORTION_CORRECTION_MODE_OFF);
        // The lens as it stands for this frame, its focus breathing.
        when(result.get(CaptureResult.LENS_INTRINSIC_CALIBRATION)).thenReturn(
                new float[] {3030, 3030, 2016, 1512, 0});

        FrameCalibration.Frame frame = FrameCalibration.frame(result);
        assertNotNull(frame);
        LensCalibration calibration = FrameCalibration.calibrate(
                FrameCalibration.lens(of(calibrated())), frame, 4032, 3024);

        assertEquals(123_456_789L, frame.timestampNs);
        assertArrayEquals(new float[] {3030, 3030, 2016, 1512, 0}, calibration.getIntrinsics(),
                1e-2f);
        assertEquals(8, calibration.getExposureTime(TimeUnit.MILLISECONDS));
        assertEquals(8_000, calibration.getExposureTime(TimeUnit.MICROSECONDS));
        assertEquals(16_500_000L, calibration.getRollingShutterSkew(TimeUnit.NANOSECONDS));
        assertEquals(16, calibration.getRollingShutterSkew(TimeUnit.MILLISECONDS));

        when(result.get(CaptureResult.SCALER_CROP_REGION)).thenReturn(null);
        assertNull("no crop region, no place on the sensor", FrameCalibration.frame(result));
    }

    @Test
    public void aFrameOnlyTakesAPositionWhereTheLensIsMeasuredFromTheGyroscope() {
        FrameCalibration.Frame withPosition = new FrameCalibration.Frame(1, PRE_CORRECTION, 1,
                false, 0, 0, null, null, new float[] {0, 0, 1, 0}, new float[] {0.03f, 0, 0});

        LensCalibration fromMainCamera = FrameCalibration.calibrate(
                FrameCalibration.lens(of(calibrated())), withPosition, 4032, 3024);
        Map<CameraCharacteristics.Key<?>, Object> values = calibrated();
        values.put(CameraCharacteristics.LENS_POSE_TRANSLATION, new float[] {0.01f, 0, 0});
        values.put(CameraCharacteristics.LENS_POSE_REFERENCE,
                CameraCharacteristics.LENS_POSE_REFERENCE_GYROSCOPE);
        LensCalibration fromGyroscope = FrameCalibration.calibrate(
                FrameCalibration.lens(of(values)), withPosition, 4032, 3024);

        assertArrayEquals(new float[] {0, 0, 1, 0}, fromMainCamera.getPoseRotation(), 0);
        assertNull(fromMainCamera.getPoseTranslation());
        assertArrayEquals(new float[] {0.03f, 0, 0}, fromGyroscope.getPoseTranslation(), 0);
    }

    private static FrameCalibration.Frame frame(Rect crop, float zoom, boolean corrected) {
        return new FrameCalibration.Frame(1, crop, zoom, corrected, 0, 0, null, null, null,
                null);
    }

    /** A calibrated camera: its arrays and intrinsics. */
    private static Map<CameraCharacteristics.Key<?>, Object> calibrated() {
        Map<CameraCharacteristics.Key<?>, Object> values = new HashMap<>();
        values.put(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, ACTIVE);
        values.put(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE,
                PRE_CORRECTION);
        values.put(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION, INTRINSICS.clone());
        return values;
    }

    /** Characteristics that answer from a map. */
    private static FrameCalibration.Characteristics of(
            Map<CameraCharacteristics.Key<?>, Object> values) {
        return new FrameCalibration.Characteristics() {
            @SuppressWarnings("unchecked")
            @Override
            public <T> T get(CameraCharacteristics.Key<T> key) {
                // Each value was put under the key it answers, so it is of that key's type.
                return (T) values.get(key);
            }
        };
    }
}
