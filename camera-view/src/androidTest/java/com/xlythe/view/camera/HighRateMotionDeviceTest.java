package com.xlythe.view.camera;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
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

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A recording's motion track at the rate the app may read its sensors: as fast as they go when it
 * holds HIGH_SAMPLING_RATE_SENSORS, and at most 200 readings a second when it does not, on each
 * backend. Which one a run checks depends on whether the test package declares the permission.
 */
@RunWith(Parameterized.class)
public final class HighRateMotionDeviceTest {
    private static final String TAG = "HighRateMotionTest";
    private static final long TIMEOUT_SECONDS = 30;

    /** How long each recording runs. */
    private static final long RECORD_MILLIS = 4_000;

    /** The most readings a second without the permission, with room for a sensor's jitter. */
    private static final double CAPPED_RATE = 220;

    /** How close to the sensor's own fastest rate a full-rate track must come. */
    private static final double FULL_RATE_SHARE = 0.6;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public HighRateMotionDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("no camera on this device", context.getPackageManager()
                .hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
        DeviceState.assumeTheBackendCanRecord(backend);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void theTrackIsReadAtTheRateTheAppMayReadItsSensors() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        SensorManager manager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        Sensor gyroscope = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        Assume.assumeTrue("no gyroscope", gyroscope != null);
        boolean fullRate = MotionRecorder.mayReadAtFullRate(context);
        File file = new File(context.getCacheDir(), "rate-" + backend + ".mp4");
        try {
            record(file);
            List<MediaTags.MotionSample> samples = MediaTags.open(file).getMotionSamples();
            double gyroscopeRate = rate(samples, MediaTags.MotionSample.TYPE_GYROSCOPE);
            double accelerometerRate = rate(samples,
                    MediaTags.MotionSample.TYPE_ACCELEROMETER);
            double fastest = gyroscope.getMinDelay() > 0 ? 1e6 / gyroscope.getMinDelay() : 0;
            Log.i(TAG, String.format(Locale.US,
                    "%s %s sdk=%d fullRate=%b gyroscope=%.1fHz (fastest %.1fHz) "
                            + "accelerometer=%.1fHz samples=%d bytes=%d",
                    Build.MODEL, backend, Build.VERSION.SDK_INT, fullRate, gyroscopeRate,
                    fastest, accelerometerRate, samples.size(), file.length()));
            if (fullRate && fastest > CAPPED_RATE) {
                assertTrue(backend + " read the gyroscope at " + gyroscopeRate
                                + " a second, against the " + fastest + " it goes",
                        gyroscopeRate >= FULL_RATE_SHARE * fastest);
            } else {
                assertTrue(backend + " read the gyroscope at " + gyroscopeRate
                        + " a second without the permission", gyroscopeRate <= CAPPED_RATE);
                assertTrue(backend + " read the gyroscope at " + gyroscopeRate + " a second",
                        gyroscopeRate > 0);
            }
        } finally {
            assertTrue(!file.exists() || file.delete());
        }
    }

    /** Readings a second of one type, across the track. */
    private static double rate(List<MediaTags.MotionSample> samples, int type) {
        List<Long> times = new ArrayList<>();
        for (MediaTags.MotionSample sample : samples) {
            if (sample.getType() == type) {
                times.add(sample.getTime(TimeUnit.MICROSECONDS));
            }
        }
        if (times.size() < 2) {
            return 0;
        }
        long spanUs = times.get(times.size() - 1) - times.get(0);
        return spanUs <= 0 ? 0 : (times.size() - 1) * 1e6 / spanUs;
    }

    private void record(File file) throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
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
            onMain(() -> camera.setFlash(CameraView.Flash.OFF));
            CountDownLatch finished = new CountDownLatch(1);
            AtomicReference<File> saved = new AtomicReference<>();
            try {
                onMain(() -> {
                    camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                        @Override public void onVideoConfirmation() {}

                        @Override public void onVideoCaptured(File f) {
                            saved.set(f);
                            finished.countDown();
                        }

                        @Override public void onFailure() {
                            finished.countDown();
                        }
                    });
                    camera.startRecording(file);
                });
                Thread.sleep(RECORD_MILLIS);
                onMain(camera::stopRecording);
                assertTrue("the " + backend + " recording never reported",
                        finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            } finally {
                scenario.onActivity(activity -> activity.getCameraView().close());
            }
            Assume.assumeTrue("this device's encoder produced no video on " + backend,
                    saved.get() != null && saved.get().length() > 0);
        }
    }

    @NonNull
    @Override
    public String toString() {
        return backend + " on " + Build.MODEL;
    }
}
