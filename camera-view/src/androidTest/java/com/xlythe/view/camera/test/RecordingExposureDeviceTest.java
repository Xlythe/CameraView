package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.graphics.Bitmap;
import android.hardware.Camera;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A recording leaves the camera as it was: on the old camera API, every parameter is as it was
 * before the recording; on the other backends, once the camera has metered the scene again, the
 * preview is as bright as it was before it.
 *
 * <p>Brightness is the mean over screenshots held in memory, settled first: until the average
 * over the last second matches the second before it. The scene doesn't change, so a preview
 * brighter or darker afterwards is the camera left set up differently. The old API's brightness
 * is logged rather than held to: on the API 37 emulator its camera service keeps metering about
 * 20 levels brighter after a recording, with every parameter as it was, and restarting the
 * preview doesn't change that either. The back camera is used unless
 * {@code -e exposure_lens front} asks for the front one.</p>
 */
@RunWith(Parameterized.class)
public final class RecordingExposureDeviceTest {
    private static final String TAG = "RecordingExposure";

    private static final long TIMEOUT_SECONDS = 30;

    /** How long the recording runs, long enough for its session to meter the scene. */
    private static final long RECORDING_MILLIS = 3_000;

    /** How long each stretch of brightness readings is that settling compares. */
    private static final long WINDOW_MILLIS = 1_000;

    /** How far apart two stretches may be, out of 255, for the exposure to count as settled. */
    private static final double SETTLED = 3;

    /**
     * How far the preview's brightness may be from where it was, out of 255. The emulator's scene
     * flickers by about 5 as it shakes; a camera set up differently moves it by tens.
     */
    private static final double TOLERANCE = 8;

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

    public RecordingExposureDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(backend);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aRecordingLeavesTheCameraAsItWas() throws Exception {
        File file = File.createTempFile("exposure", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            CountDownLatch captured = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                if ("front".equals(
                        InstrumentationRegistry.getArguments().getString("exposure_lens"))) {
                    camera.setLensFacing(CameraView.LensFacing.FRONT);
                }
                DeviceState.turnTheFlashOff(camera);
                camera.setShutterSoundEnabled(false);
                camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File saved) {
                        captured.countDown();
                    }

                    @Override public void onFailure() {
                        captured.countDown();
                    }
                });
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override public void onCameraClosed() {}
                        });
                if (camera.isOpen()) {
                    opened.countDown();
                } else {
                    camera.open();
                }
            });
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            assertNotNull(camera);

            double before = settledBrightness(camera, "before");
            Map<String, String> parametersBefore = parameters(scenario);
            scenario.onActivity(activity -> activity.getCameraView().startRecording(file));
            Thread.sleep(RECORDING_MILLIS);
            scenario.onActivity(activity -> activity.getCameraView().stopRecording());
            assertTrue("the recording never reported",
                    captured.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue("nothing was recorded", file.length() > 0);
            double after = settledBrightness(camera, "after");
            Map<String, String> parametersAfter = parameters(scenario);
            scenario.onActivity(activity -> activity.getCameraView().close());

            String changed = changed(parametersBefore, parametersAfter);
            Log.i(TAG, String.format(Locale.US, "%s: preview %.1f before the recording, %.1f"
                            + " after; parameters changed: %s", backend, before, after, changed));
            if (backend == CameraView.Backend.LEGACY) {
                assertEquals("the recording left the old API's parameters changed", "none",
                        changed);
            } else {
                assertEquals(backend + " left the preview a different brightness", before, after,
                        TOLERANCE);
            }
        } finally {
            file.delete();
        }
    }

    /**
     * Waits for the preview's brightness to settle, and returns it: the average over the last
     * second, once that matches the second before it.
     */
    private static double settledBrightness(@NonNull CameraView camera, @NonNull String moment)
            throws InterruptedException {
        long startedAt = SystemClock.uptimeMillis();
        long deadline = startedAt + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        List<Long> times = new ArrayList<>();
        List<Double> means = new ArrayList<>();
        while (true) {
            Bitmap shot = ShownFrames.onScreen(camera);
            long now = SystemClock.uptimeMillis();
            times.add(now);
            means.add(SteadyModeSwitchDeviceTest.Moment.meanBrightness(shot));
            shot.recycle();
            if (now - startedAt >= 2 * WINDOW_MILLIS) {
                double latest = average(times, means, now - WINDOW_MILLIS, now);
                double previous = average(times, means, now - 2 * WINDOW_MILLIS,
                        now - WINDOW_MILLIS);
                if (Math.abs(latest - previous) <= SETTLED) {
                    Log.i(TAG, String.format(Locale.US, "%s settled at %.1f after %d ms", moment,
                            latest, now - startedAt));
                    return latest;
                }
            }
            assertTrue("the preview's brightness " + moment + " never settled: " + means,
                    now < deadline);
            Thread.sleep(100);
        }
    }

    /** The average of the readings taken after one time, up to and including another. */
    private static double average(@NonNull List<Long> times, @NonNull List<Double> readings,
            long after, long until) {
        double sum = 0;
        int count = 0;
        for (int i = 0; i < times.size(); i++) {
            if (times.get(i) > after && times.get(i) <= until) {
                sum += readings.get(i);
                count++;
            }
        }
        return count == 0 ? Double.NaN : sum / count;
    }

    /**
     * The old camera API's parameters, by name, for the log; empty on the other backends, or
     * where they can't be read.
     */
    @NonNull
    private static Map<String, String> parameters(
            @NonNull ActivityScenario<CameraTestActivity> scenario) {
        Map<String, String> parameters = new TreeMap<>();
        scenario.onActivity(activity -> {
            Camera camera = legacyCamera(activity.getCameraView());
            if (camera == null) {
                return;
            }
            try {
                for (String pair : camera.getParameters().flatten().split(";")) {
                    int equals = pair.indexOf('=');
                    if (equals > 0) {
                        parameters.put(pair.substring(0, equals), pair.substring(equals + 1));
                    }
                }
            } catch (RuntimeException error) {
                Log.w(TAG, "The camera's parameters could not be read", error);
            }
        });
        return parameters;
    }

    /** The old camera API's camera behind a view, read for the log only. */
    @Nullable
    private static Camera legacyCamera(@NonNull CameraView view) {
        try {
            Field moduleField = CameraView.class.getDeclaredField("mCameraModule");
            moduleField.setAccessible(true);
            Object module = moduleField.get(view);
            if (module == null) {
                return null;
            }
            Field cameraField = module.getClass().getDeclaredField("mCamera");
            cameraField.setAccessible(true);
            Object camera = cameraField.get(module);
            return camera instanceof Camera ? (Camera) camera : null;
        } catch (ReflectiveOperationException error) {
            return null;
        }
    }

    /** The parameters whose values changed, as name: before -> after. */
    @NonNull
    private static String changed(@NonNull Map<String, String> before,
            @NonNull Map<String, String> after) {
        StringBuilder changes = new StringBuilder();
        for (Map.Entry<String, String> entry : after.entrySet()) {
            String was = before.get(entry.getKey());
            if (!entry.getValue().equals(was)) {
                changes.append(entry.getKey()).append(": ").append(was).append(" -> ")
                        .append(entry.getValue()).append("; ");
            }
        }
        for (String key : before.keySet()) {
            if (!after.containsKey(key)) {
                changes.append(key).append(": ").append(before.get(key)).append(" -> gone; ");
            }
        }
        return changes.length() == 0 ? "none" : changes.toString();
    }
}
