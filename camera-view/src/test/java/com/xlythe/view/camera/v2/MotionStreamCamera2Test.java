package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.hardware.camera2.params.OisSample;
import android.media.Image;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.CameraReadings;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.LensCalibration;
import com.xlythe.view.camera.MotionAccess;
import com.xlythe.view.camera.MotionStream;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.ShadowSensorManager;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * On Camera2, each frame a frame stream reads keeps what the camera said of it, for its lens
 * calibration, and a motion stream asks the preview for the lens's shifts where the camera can
 * say them, and hands them out.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class MotionStreamCamera2Test {
    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    private Frames frames;
    private final List<MotionStream.Sample> heard = new CopyOnWriteArrayList<>();

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        context = RuntimeEnvironment.getApplication();
        // The stream hands every sample out on the sensors' thread, which runs only with a sensor.
        ShadowSensorManager.reset();
        shadowOf((SensorManager) context.getSystemService(
                Context.SENSOR_SERVICE)).addSensor(
                SensorBuilder.newBuilder().setType(Sensor.TYPE_GYROSCOPE).build());
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        frames = new Frames();
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.SCALER_CROP_REGION,
                new Rect(0, 0, 4000, 3000));
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.SENSOR_EXPOSURE_TIME,
                10_000_000L);
        ShadowCallbackCameraCaptureSession.setResultValue(
                CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW, 20_000_000L);
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        frames.release();
    }

    @Test
    public void aFrameStreamsFramesAreCalibrated() throws Exception {
        module.open();
        FakeCamera2.idleMainLooper();
        ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
        FakeCamera2.idleMainLooper();
        long previewFrame = ShadowCallbackCameraCaptureSession.getLastSensorTimestamp();
        assertNull("the preview alone keeps nothing of its frames",
                MotionAccess.lensCalibration(module, previewFrame, 1920, 1080));

        module.attachSurface(frames);
        FakeCamera2.idleMainLooper();
        FakeCamera2.idleMainLooper();
        ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
        FakeCamera2.idleMainLooper();
        long analyzed = ShadowCallbackCameraCaptureSession.getLastSensorTimestamp();

        LensCalibration calibration = MotionAccess.lensCalibration(module, analyzed, 1920, 1080);
        assertNotNull(calibration);
        // The fake camera has no calibration, so its focal length and sensor size stand in:
        // a 16:9 frame 1920 across the 4000 by 3000 sensor, from row 375.
        float scale = 1920f / 4000;
        assertArrayEquals(new float[] {focalX() * scale, focalY() * scale, 960, 540, 0},
                calibration.getIntrinsics(), 1e-2f);
        assertEquals(10, calibration.getExposureTime(TimeUnit.MILLISECONDS));
        assertEquals(20, calibration.getRollingShutterSkew(TimeUnit.MILLISECONDS));
        assertNull("a frame the camera never said anything of",
                MotionAccess.lensCalibration(module, analyzed + 1, 1920, 1080));
    }

    @Test
    public void aFrameStreamsFramesCarryTheirReadingsAndTheirPlace() throws Exception {
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.SENSOR_SENSITIVITY, 200);
        ShadowCallbackCameraCaptureSession.setResultValue(
                CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST, 150);
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.LENS_FOCUS_DISTANCE, 2.5f);
        module.open();
        FakeCamera2.idleMainLooper();
        module.attachSurface(frames);
        FakeCamera2.idleMainLooper();
        FakeCamera2.idleMainLooper();
        long[] stamps = new long[3];
        for (int i = 0; i < stamps.length; i++) {
            ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
            FakeCamera2.idleMainLooper();
            stamps[i] = ShadowCallbackCameraCaptureSession.getLastSensorTimestamp();
        }

        CameraReadings readings = MotionAccess.capturedReadings(module, stamps[2]);
        assertNotNull(readings);
        assertEquals("the sensor's ISO boosted, as Exif has it", 300, readings.getIso());
        assertEquals(10, readings.getExposureTime(TimeUnit.MILLISECONDS));
        assertEquals(2.5f, readings.getFocusDistance(), 0f);
        long first = MotionAccess.capturedSequence(module, stamps[0]);
        assertTrue(first >= 0);
        assertEquals(first + 1, MotionAccess.capturedSequence(module, stamps[1]));
        assertEquals(first + 2, MotionAccess.capturedSequence(module, stamps[2]));
        assertEquals(-1, MotionAccess.capturedSequence(module, stamps[2] + 1));
    }

    @Test
    public void aFramesCalibrationWaitsForTheCameraToSayHowItWasCaptured() throws Exception {
        module.open();
        FakeCamera2.idleMainLooper();
        Rect sensor = new Rect(0, 0, 4000, 3000);
        MotionAccess.frameDetails(module, 1_000_000L, sensor);
        // Longer than any stall a busy machine has, so that only whether the calibration waits is
        // tested, and not how long the machine takes to get round to the result.
        long waitMillis = TimeUnit.SECONDS.toMillis(5);
        MotionAccess.setFrameDetailsWait(module, waitMillis);
        Thread analysis = Thread.currentThread();
        // The camera says how the frame was captured once the calibration is waiting for it.
        Thread result = new Thread(() -> {
            awaitCalibrationWaiting(analysis);
            MotionAccess.frameDetails(module, 2_000_000L, sensor);
        });

        result.start();
        LensCalibration late = MotionAccess.lensCalibration(module, 2_000_000L, 4000, 3000);
        result.join();

        assertNotNull("the frame's result came a little after the frame", late);
        long start = System.nanoTime();
        assertNull("one the camera passed over without a word",
                MotionAccess.lensCalibration(module, 1_500_000L, 4000, 3000));
        // Half the wait, as before the wait was lengthened: back at once, not at the wait's end.
        assertTrue("and is not waited for",
                System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(waitMillis / 2));
    }

    @Test
    public void aMotionStreamAsksThePreviewForTheLensShiftsAndHandsThemOut() {
        offerOisData();
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.STATISTICS_OIS_SAMPLES,
                new OisSample[] {new OisSample(5_000, 40, -20)});
        module.open();
        FakeCamera2.idleMainLooper();
        assertNull("not asked for without a stream",
                repeating().get(CaptureRequest.STATISTICS_OIS_DATA_MODE));

        MotionStream stream = MotionAccess.startMotionStream(module, heard::add);
        FakeCamera2.idleMainLooper();
        assertEquals(Integer.valueOf(CaptureRequest.STATISTICS_OIS_DATA_MODE_ON),
                repeating().get(CaptureRequest.STATISTICS_OIS_DATA_MODE));
        ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
        FakeCamera2.idleMainLooper();

        MotionStream.Sample shift = null;
        for (int i = 0; i < 200 && shift == null; i++) {
            for (MotionStream.Sample sample : heard) {
                if (sample.getType() == MotionStream.Sample.TYPE_LENS_SHIFT) {
                    shift = sample;
                }
            }
            if (shift == null) {
                sleep();
            }
        }
        assertNotNull(shift);
        assertEquals(5_000, shift.getTimestamp(TimeUnit.NANOSECONDS));
        assertArrayEquals(new float[] {40 / focalX(), -20 / focalY()},
                shift.getValues(), 1e-7f);

        MotionAccess.stopMotionStream(stream);
        FakeCamera2.idleMainLooper();
        assertNull("no longer asked for once the stream stops",
                repeating().get(CaptureRequest.STATISTICS_OIS_DATA_MODE));
    }

    @Test
    public void aCameraThatCannotTellIsNotAskedForTheLensShifts() {
        module.open();
        FakeCamera2.idleMainLooper();
        int requests = ShadowCallbackCameraCaptureSession.getRepeatingRequests().size();

        MotionStream stream = MotionAccess.startMotionStream(module, heard::add);
        FakeCamera2.idleMainLooper();

        assertEquals("the preview is left running as it was", requests,
                ShadowCallbackCameraCaptureSession.getRepeatingRequests().size());
        assertNull(repeating().get(CaptureRequest.STATISTICS_OIS_DATA_MODE));
        assertTrue(module.streamsMotion());
        MotionAccess.stopMotionStream(stream);
    }

    /**
     * The back camera's focal length across its sensor, in pixels, worked out as it has no
     * calibration: its focal length times the 4000 by 3000 array's pixels to the millimetre.
     */
    private float focalX() {
        CameraCharacteristics back = back();
        return back.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)[0] * 4000
                / back.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE).getWidth();
    }

    /** The back camera's focal length down its sensor, in pixels. */
    private float focalY() {
        CameraCharacteristics back = back();
        return back.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)[0] * 3000
                / back.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE).getHeight();
    }

    private CameraCharacteristics back() {
        try {
            return context.getSystemService(CameraManager.class)
                    .getCameraCharacteristics(FakeCamera2.BACK_ID);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Waits, for up to five seconds, until the thread waits in a frame's lens calibration for
     * what the camera says of the frame.
     */
    private static void awaitCalibrationWaiting(@NonNull Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (thread.getState() == Thread.State.TIMED_WAITING) {
                for (StackTraceElement frame : thread.getStackTrace()) {
                    if (frame.getMethodName().endsWith("getLensCalibration")) {
                        return;
                    }
                }
            }
            Thread.yield();
        }
    }

    /** Gives the sensors' thread 10 ms to hand out what was posted to it. */
    private static void sleep() {
        try {
            Thread.sleep(10);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void offerOisData() {
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES, new int[] {
                        CameraCharacteristics.STATISTICS_OIS_DATA_MODE_OFF,
                        CameraCharacteristics.STATISTICS_OIS_DATA_MODE_ON});
    }

    private static CaptureRequest repeating() {
        CaptureRequest request = ShadowCallbackCameraCaptureSession.getLastRepeatingRequest();
        assertNotNull("expected a repeating request", request);
        return request;
    }

    /** A frame stream that hands the camera one surface, however often it is asked. */
    private static final class Frames implements FrameStream.FrameSurfaceProvider {
        /** What the stream's frames would be written into. */
        private final SurfaceTexture texture = new SurfaceTexture(0);

        /** The surface handed to the camera. */
        private final Surface surface = new Surface(texture);

        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            return surface;
        }

        @Nullable
        @Override
        public Size getMaxSize() {
            return null;
        }

        @Override
        public int getImageFormat() {
            return ImageFormat.YUV_420_888;
        }

        @Override
        public void offerFrame(@NonNull Image image, int orientation, boolean flipped,
                @NonNull Runnable release) {
            release.run();
        }

        void release() {
            surface.release();
            texture.release();
        }
    }
}
