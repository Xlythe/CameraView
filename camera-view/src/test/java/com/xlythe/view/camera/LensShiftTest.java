package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.hardware.Camera;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OisSample;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.legacy.LegacyCameraModule;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowSensorManager;

import java.lang.reflect.Field;
import java.util.List;

/**
 * How far optical stabilisation moved the picture, as a camera reports it with each frame of a
 * recording: asked for where the camera offers it, read out of each result, and kept on the
 * gyroscope's clock until the recording is written.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 37})
public class LensShiftTest {
    private Context context;
    private MotionRecorder recorder;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        ShadowSensorManager.reset();
        SensorManager sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        shadowOf(sensors).addSensor(SensorBuilder.newBuilder()
                .setType(Sensor.TYPE_GYROSCOPE).build());
        recorder = new MotionRecorder(context);
        // The old API's module asks its camera which way it faces as a recording starts.
        Camera.CameraInfo back = new Camera.CameraInfo();
        back.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        back.orientation = 90;
        ShadowCamera.addCameraInfo(0, back);
    }

    @After
    public void tearDown() {
        recorder.discard();
        ShadowCamera.clearCameraInfo();
    }

    @Test
    public void shiftsAreKeptOnlyWhileRecording() {
        recorder.onLensShifts(new long[] {1_000}, new float[] {1}, new float[] {2}, 0, 0);
        recorder.start(90, false, 1, 90);
        recorder.onLensShifts(new long[] {2_000, 3_000}, new float[] {0.5f, -0.25f},
                new float[] {1.5f, 2}, 0, 0);
        recorder.stop();
        recorder.onLensShifts(new long[] {4_000}, new float[] {9}, new float[] {9}, 0, 0);

        List<MotionRecorder.LensShift> shifts = recorder.takeLensShifts();

        assertEquals(2, shifts.size());
        assertEquals(2_000, shifts.get(0).timeNs);
        assertEquals(0.5f, shifts.get(0).x, 0);
        assertEquals(1.5f, shifts.get(0).y, 0);
        assertEquals(-0.25f, shifts.get(1).x, 0);
        assertTrue("handed over once", recorder.takeLensShifts().isEmpty());
    }

    @Test
    public void aCameraOnTheMonotonicClockIsMovedToTheGyroscopes() {
        recorder.start(90, false, 1, 90);
        // The device slept for five seconds, which the monotonic clock did not count.
        long monotonicNow = 20_000_000_000L;
        long elapsedNow = 25_000_000_000L;

        recorder.onLensShifts(new long[] {monotonicNow - 1_000_000}, new float[] {1},
                new float[] {1}, monotonicNow, elapsedNow);
        recorder.onLensShifts(new long[] {elapsedNow - 2_000_000}, new float[] {1},
                new float[] {1}, monotonicNow, elapsedNow);

        List<MotionRecorder.LensShift> shifts = recorder.takeLensShifts();
        assertEquals(elapsedNow - 1_000_000, shifts.get(0).timeNs);
        assertEquals("already on the gyroscope's clock", elapsedNow - 2_000_000,
                shifts.get(1).timeNs);
    }

    @Test
    public void aNewRecordingAndADiscardForgetTheShifts() {
        recorder.start(90, false, 1, 90);
        recorder.onLensShifts(new long[] {1}, new float[] {1}, new float[] {1}, 0, 0);
        recorder.start(90, false, 1, 90);
        assertTrue(recorder.takeLensShifts().isEmpty());

        recorder.onLensShifts(new long[] {1}, new float[] {1}, new float[] {1}, 0, 0);
        recorder.discard();
        assertTrue(recorder.takeLensShifts().isEmpty());
    }

    @Test
    public void unevenArraysKeepOnlyWhatEachHas() {
        recorder.start(90, false, 1, 90);
        recorder.onLensShifts(new long[] {1, 2, 3}, new float[] {1, 2}, new float[] {1, 2, 3},
                0, 0);
        assertEquals(2, recorder.takeLensShifts().size());
    }

    @Test
    public void aResultsSamplesReachTheModule() {
        TotalCaptureResult result = mock(TotalCaptureResult.class);
        when(result.get(CaptureResult.STATISTICS_OIS_SAMPLES)).thenReturn(new OisSample[] {
                new OisSample(5_000, 0.75f, -1.25f), new OisSample(6_000, 0.5f, -1f)});
        CameraView view = new CameraView(context);
        ICameraModule module = new LegacyCameraModule(view);
        module.startRecordingMotion();
        MotionRecorder motion = motionOf(module);

        LensShifts.report(module, result);

        List<MotionRecorder.LensShift> shifts = motion.takeLensShifts();
        assertEquals(2, shifts.size());
        assertEquals(0.75f, shifts.get(0).x, 0);
        assertEquals(-1f, shifts.get(1).y, 0);
        module.stopRecordingMotion();
    }

    @Test
    public void aResultWithoutSamplesReportsNothing() {
        TotalCaptureResult result = mock(TotalCaptureResult.class);
        CameraView view = new CameraView(context);
        ICameraModule module = new LegacyCameraModule(view);
        module.startRecordingMotion();

        LensShifts.report(module, result);
        when(result.get(CaptureResult.STATISTICS_OIS_SAMPLES)).thenReturn(new OisSample[0]);
        LensShifts.report(module, result);

        assertTrue(motionOf(module).takeLensShifts().isEmpty());
        module.stopRecordingMotion();
    }

    /** The module's motion recorder, made by its first recording. */
    private static MotionRecorder motionOf(ICameraModule module) {
        try {
            Field field = ICameraModule.class.getDeclaredField("mMotion");
            field.setAccessible(true);
            return (MotionRecorder) field.get(module);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
