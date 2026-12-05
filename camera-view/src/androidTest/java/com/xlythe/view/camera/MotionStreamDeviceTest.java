package com.xlythe.view.camera;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.util.Log;
import android.util.Size;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.test.CameraTestActivity;
import com.xlythe.view.camera.test.DeviceState;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The live motion stream beside frame analysis on each backend: samples arrive, on the clock the
 * frames are stamped with; gravity, read by the test itself in the device's axes, comes out along
 * the back camera's lens the other way, and where the device stands upright, up the upright
 * frame; and each analyzed frame's lens calibration puts its optical centre near its middle. The
 * old camera API has no frames to analyze, so it streams motion alone.
 */
@RunWith(Parameterized.class)
public final class MotionStreamDeviceTest {
    private static final String TAG = "MotionStreamTest";
    private static final long TIMEOUT_SECONDS = 30;

    /** How long the stream runs. */
    private static final long STREAM_MILLIS = 3_000;

    /** How far a frame may be from the nearest sample on a shared clock: 100 ms. */
    private static final long CLOCK_TOLERANCE_NS = 100_000_000L;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public MotionStreamDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("no camera on this device", context.getPackageManager()
                .hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
        SensorManager sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        Assume.assumeTrue("no accelerometer",
                sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void theStreamSharesTheFramesClockAndAxes() throws Exception {
        boolean analyzes = backend != CameraView.Backend.LEGACY;
        if (analyzes) {
            DeviceState.assumeYuvBuffersWork();
        }
        List<MotionStream.Sample> samples = new CopyOnWriteArrayList<>();
        List<long[]> frames = new CopyOnWriteArrayList<>();
        AtomicReference<LensCalibration> calibration = new AtomicReference<>();
        AtomicReference<Size> calibratedSize = new AtomicReference<>();
        // Gravity as the device reads it, summed, and how many readings: x, y, z and count.
        double[] device = new double[4];
        SensorManager sensors = (SensorManager) ApplicationProvider.getApplicationContext()
                .getSystemService(Context.SENSOR_SERVICE);
        SensorEventListener deviceReadings = new SensorEventListener() {
            @Override public void onSensorChanged(SensorEvent event) {
                synchronized (device) {
                    for (int i = 0; i < 3; i++) {
                        device[i] += event.values[i];
                    }
                    device[3]++;
                }
            }

            @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };
        sensors.registerListener(deviceReadings,
                sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER),
                SensorManager.SENSOR_DELAY_GAME);
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            try {
                boolean started = onMain(() -> camera.startMotionStream(samples::add));
                assertTrue(started);
                if (analyzes) {
                    assertTrue(onMain(() -> camera.startFrameAnalysis(frame -> {
                        // When it was exposed, and how far it turns to stand upright.
                        frames.add(new long[] {frame.getImage().getTimestamp(),
                                frame.getRotationDegrees()});
                        LensCalibration lens = frame.getLensCalibration();
                        if (lens != null && calibration.get() == null) {
                            calibratedSize.set(new Size(frame.getWidth(), frame.getHeight()));
                            calibration.set(lens);
                        }
                    }, new FrameStream.Params().setMaxSize(new Size(640, 480)))));
                }
                Thread.sleep(STREAM_MILLIS);
            } finally {
                onMain(() -> {
                    camera.stopFrameAnalysis();
                    camera.stopMotionStream();
                });
                scenario.onActivity(activity -> activity.getCameraView().close());
                sensors.unregisterListener(deviceReadings);
            }
        }
        float[] deviceGravity;
        synchronized (device) {
            assertTrue("the test read no gravity of its own", device[3] > 0);
            deviceGravity = new float[] {(float) (device[0] / device[3]),
                    (float) (device[1] / device[3]), (float) (device[2] / device[3])};
        }

        List<Long> accelerometerTimes = new ArrayList<>();
        float[] gravity = new float[3];
        int gyroscope = 0;
        for (MotionStream.Sample sample : samples) {
            if (sample.getType() == MotionStream.Sample.TYPE_ACCELEROMETER) {
                accelerometerTimes.add(sample.getTimestamp(TimeUnit.NANOSECONDS));
                float[] values = sample.getValues();
                for (int i = 0; i < 3; i++) {
                    gravity[i] += values[i];
                }
            } else if (sample.getType() == MotionStream.Sample.TYPE_GYROSCOPE) {
                gyroscope++;
            }
        }
        assertTrue("no accelerometer samples on " + backend, accelerometerTimes.size() > 10);
        for (int i = 0; i < 3; i++) {
            gravity[i] /= accelerometerTimes.size();
        }
        double magnitude = Math.sqrt(gravity[0] * gravity[0] + gravity[1] * gravity[1]
                + gravity[2] * gravity[2]);
        assertEquals("gravity's size on " + backend, 9.81, magnitude, 1.5);
        // The back camera looks out of the back of the device: its z is the device's -z.
        assertEquals(backend + ": gravity along the lens", -deviceGravity[2], gravity[2], 1.0);
        boolean standing = Math.abs(deviceGravity[2]) < 0.5 * magnitude;
        String clock = "no frames";
        String upright = "no frames";
        if (analyzes) {
            assertTrue("no frames analyzed on " + backend, frames.size() > 5);
            // Each frame lands among the samples, on the same clock.
            List<Long> times = new ArrayList<>(accelerometerTimes);
            Collections.sort(times);
            long worst = 0;
            for (long[] frame : frames) {
                worst = Math.max(worst, nearest(times, frame[0]));
            }
            clock = "frames within " + worst / 1_000_000 + " ms of a sample";
            assertTrue(backend + ": " + clock, worst < CLOCK_TOLERANCE_NS);
            // Turned upright as the frame turns, gravity's reaction points up the picture, where
            // the device stands rather than lies flat.
            int rotation = (int) frames.get(0)[1];
            float[] up = uprightVector(gravity[0], gravity[1], rotation);
            upright = String.format(Locale.US, "upright (%.2f, %.2f) at %d degrees", up[0],
                    up[1], rotation);
            if (standing) {
                assertTrue(backend + ": the accelerometer reads " + upright
                        + ", not up the picture", up[1] < -0.8 * magnitude);
            }
            LensCalibration lens = calibration.get();
            assertNotNull("no frame was calibrated on " + backend, lens);
            float[] k = lens.getIntrinsics();
            Size size = calibratedSize.get();
            assertTrue(backend + ": " + lens, k[0] > 0 && k[1] > 0);
            assertEquals(backend + ": " + lens, size.getWidth() / 2f, k[2],
                    size.getWidth() * 0.1f);
            assertEquals(backend + ": " + lens, size.getHeight() / 2f, k[3],
                    size.getHeight() * 0.1f);
            Log.i(TAG, String.format(Locale.US, "%s API %d %s: %dx%d %s", Build.MODEL,
                    Build.VERSION.SDK_INT, backend, size.getWidth(), size.getHeight(), lens));
        }
        Log.i(TAG, String.format(Locale.US,
                "%s API %d %s: %d accelerometer and %d gyroscope samples, %d frames, gravity "
                        + "(%.2f, %.2f, %.2f) in the frame and (%.2f, %.2f, %.2f) on the "
                        + "device, %s, %s%s",
                Build.MODEL, Build.VERSION.SDK_INT, backend, accelerometerTimes.size(), gyroscope,
                frames.size(), gravity[0], gravity[1], gravity[2], deviceGravity[0],
                deviceGravity[1], deviceGravity[2], clock, upright,
                standing ? "" : " (lying flat, so not checked)"));
    }

    /** How far a time is from the nearest of some sorted times. */
    private static long nearest(List<Long> sorted, long time) {
        int index = Collections.binarySearch(sorted, time);
        if (index >= 0) {
            return 0;
        }
        int at = -index - 1;
        long best = Long.MAX_VALUE;
        if (at < sorted.size()) {
            best = Math.abs(sorted.get(at) - time);
        }
        if (at > 0) {
            best = Math.min(best, Math.abs(sorted.get(at - 1) - time));
        }
        return best;
    }

    /**
     * A vector in a frame's x and y, in the frame stood upright by turning it clockwise: each
     * quarter turn takes x to y and y to -x.
     */
    private static float[] uprightVector(float x, float y, int rotation) {
        for (int i = 0; i < ((rotation / 90) % 4 + 4) % 4; i++) {
            float turned = -y;
            y = x;
            x = turned;
        }
        return new float[] {x, y};
    }

    private CameraView open(ActivityScenario<CameraTestActivity> scenario) throws Exception {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            camera.setOnCameraStateChangedListener(
                    new CameraView.OnCameraStateChangedListener() {
                        @Override public void onCameraOpened() {
                            opened.countDown();
                        }

                        @Override public void onCameraClosed() {}
                    });
            if (camera.isOpen()) opened.countDown();
            else camera.open();
        });
        assertTrue("the " + backend + " backend did not open",
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CameraView camera = held.get();
        assertNotNull(camera);
        return camera;
    }
}
