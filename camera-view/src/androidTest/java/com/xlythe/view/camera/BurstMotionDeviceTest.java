package com.xlythe.view.camera;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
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
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Each picture of a real burst keeps the camera's motion over its own exposure, on each backend:
 * an exposure sample first, then the gyroscope and accelerometer from just before its first row
 * to just after its last, read back from the file through MediaTags. The gyroscope brackets the
 * exposure, with a reading at or before its first row and one at or after its last, even where
 * it reads no more often than the exposure lasts.
 */
@RunWith(Parameterized.class)
public final class BurstMotionDeviceTest {
    private static final String TAG = "BurstMotionTest";
    private static final long TIMEOUT_SECONDS = 30;

    /** How many pictures each burst takes. */
    private static final int COUNT = 3;

    /**
     * How far either side of the exposure a reading may be, in microseconds: the nearest one on
     * each side is kept from as far as this.
     */
    private static final long REACH_US = FrameMotion.BRACKET_NS / 1000;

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

    public BurstMotionDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("no camera on this device", context.getPackageManager()
                .hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
        SensorManager sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        Assume.assumeTrue("no gyroscope",
                sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void eachBurstPictureKeepsTheMotionOverItsExposure() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = new File(context.getCacheDir(), "burst-motion-" + backend);
        List<File> pictures = new CopyOnWriteArrayList<>();
        try {
            burst(directory, pictures);
            assertEquals("the burst lost pictures on " + backend, COUNT, pictures.size());
            for (File picture : pictures) {
                List<MediaTags.MotionSample> samples =
                        MediaTags.open(picture).getMotionSamples();
                assertTrue(picture.getName() + " kept no motion on " + backend,
                        samples.size() > 1);
                MediaTags.MotionSample exposure = samples.get(0);
                assertEquals(MediaTags.MotionSample.TYPE_EXPOSURE, exposure.getType());
                assertEquals(0, exposure.getTime(TimeUnit.MICROSECONDS));
                long exposureUs = Math.round(exposure.getValues()[0] / 1000);
                long skewUs = Math.round(exposure.getValues()[1] / 1000);
                int gyroscope = 0;
                int accelerometer = 0;
                long firstUs = Long.MAX_VALUE;
                long lastUs = Long.MIN_VALUE;
                long firstGyroscopeUs = Long.MAX_VALUE;
                long lastGyroscopeUs = Long.MIN_VALUE;
                for (MediaTags.MotionSample sample : samples.subList(1, samples.size())) {
                    long timeUs = sample.getTime(TimeUnit.MICROSECONDS);
                    firstUs = Math.min(firstUs, timeUs);
                    lastUs = Math.max(lastUs, timeUs);
                    assertTrue(picture.getName() + " has a reading " + timeUs
                                    + " us from its exposure, outside it",
                            timeUs >= -REACH_US && timeUs <= exposureUs + skewUs + REACH_US);
                    if (sample.getType() == MediaTags.MotionSample.TYPE_GYROSCOPE) {
                        gyroscope++;
                        firstGyroscopeUs = Math.min(firstGyroscopeUs, timeUs);
                        lastGyroscopeUs = Math.max(lastGyroscopeUs, timeUs);
                    } else if (sample.getType() == MediaTags.MotionSample.TYPE_ACCELEROMETER) {
                        accelerometer++;
                    }
                }
                assertTrue(picture.getName() + " has no gyroscope readings", gyroscope > 0);
                // Rounded down to the microsecond, a reading at the very end can read a
                // microsecond short of it.
                assertTrue(String.format(Locale.US, "%s's gyroscope, from %d to %d us, doesn't"
                                + " bracket its exposure of %d us", picture.getName(),
                                firstGyroscopeUs, lastGyroscopeUs, exposureUs + skewUs),
                        firstGyroscopeUs <= 0 && lastGyroscopeUs >= exposureUs + skewUs - 1);
                Log.i(TAG, String.format(Locale.US,
                        "%s API %d %s %s: exposure %d us, skew %d us, %d gyroscope and %d "
                                + "accelerometer readings from %d to %d us",
                        Build.MODEL, Build.VERSION.SDK_INT, backend, picture.getName(),
                        exposureUs, skewUs, gyroscope, accelerometer, firstUs, lastUs));
            }
        } finally {
            File[] files = directory.listFiles();
            if (files != null) {
                for (File file : files) {
                    assertTrue(file.delete());
                }
            }
        }
    }

    private void burst(@NonNull File directory, @NonNull List<File> pictures) throws Exception {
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
            CountDownLatch finished = new CountDownLatch(1);
            AtomicInteger count = new AtomicInteger(-1);
            try {
                onMain(() -> {
                    camera.setShutterSoundEnabled(false);
                    camera.startBurst(directory, COUNT, new CameraView.OnBurstListener() {
                        @Override public void onBurstImageCaptured(@NonNull File file) {
                            pictures.add(file);
                        }

                        @Override public void onBurstFinished(int taken) {
                            count.set(taken);
                            finished.countDown();
                        }
                    });
                });
                assertTrue("the " + backend + " burst never finished",
                        finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                assertEquals(COUNT, count.get());
            } finally {
                scenario.onActivity(activity -> activity.getCameraView().close());
            }
        }
    }
}
