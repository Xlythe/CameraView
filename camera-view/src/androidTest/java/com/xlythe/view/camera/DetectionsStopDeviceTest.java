package com.xlythe.view.camera;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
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

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Turning detections off holds the main thread only briefly on the real pipeline, on each
 * backend, and detections add nothing to closing the camera (#651). Neither waits for the frame
 * stream's thread, which gives the camera's surface back through the main thread as it ends, so
 * a wait for it on the main thread lasted as long as the wait was allowed to. Each hold is logged
 * under {@value #TAG}.
 */
@RunWith(Parameterized.class)
public final class DetectionsStopDeviceTest {
    private static final String TAG = "DetectionsStop";

    private static final long TIMEOUT_SECONDS = 30;

    /** How many times each is measured. */
    private static final int ROUNDS = 5;

    /** How many frames detections look at before they stop, so they stop mid-stream. */
    private static final int FRAMES = 3;

    /**
     * The longest turning detections off may hold the main thread, and the most they may add to
     * closing the camera: under the 300 ms the main thread waited for the stream's thread, with
     * room for the camera's session to be rebuilt without the stream.
     */
    private static final long MAX_HOLD_MILLIS = 200;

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

    /** The backend under test. */
    private final CameraView.Backend backend;

    public DetectionsStopDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("no camera on this device",
                context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** Turning detections off holds the main thread only briefly, every time. */
    @Test
    public void turningDetectionsOffHoldsTheMainThreadBriefly() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            long[] holds = new long[ROUNDS];
            for (int round = 0; round < ROUNDS; round++) {
                startDetections(camera);
                holds[round] = holdOf(() -> camera.setDetections(0));
            }
            assertBrief("setDetections(0)", holds);
        }
    }

    /**
     * Closing the camera with detections on holds the main thread no longer than closing it with
     * them off. The camera's own close may hold it: the old API's camera is released there.
     */
    @Test
    public void detectionsAddNothingToClosingTheCamera() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            long[] without = new long[ROUNDS];
            long[] with = new long[ROUNDS];
            // Taken in turn, so a device slowing as it warms slows both alike. Each close comes
            // once detections have looked at a few frames, so the camera has settled either way;
            // for the one without them, they are turned off just before.
            for (int round = 0; round < ROUNDS; round++) {
                if (round > 0) {
                    reopen(camera);
                }
                startDetections(camera);
                onMain(() -> camera.setDetections(0));
                without[round] = holdOf(camera::close);
                reopen(camera);
                startDetections(camera);
                with[round] = holdOf(camera::close);
            }
            Log.i(TAG, backend + " close() held the main thread for " + Arrays.toString(without)
                    + " ms with detections off, " + Arrays.toString(with) + " ms with them on");
            assertTrue(backend + " detections held close() up: " + Arrays.toString(without)
                            + " ms without them, " + Arrays.toString(with) + " ms with them",
                    median(with) - median(without) < MAX_HOLD_MILLIS);
        }
    }

    /** Turns document detection on, and waits for it to look at a few frames. */
    private void startDetections(@NonNull CameraView camera) throws InterruptedException {
        int supported = onMain(() -> camera.setDetections(Suggestion.DOCUMENT));
        Assume.assumeTrue("documents cannot be found on " + backend,
                (supported & Suggestion.DOCUMENT) != 0);
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (onMain(() -> analysisCount(camera)) < FRAMES) {
            assertTrue(backend + " detections never looked at " + FRAMES + " frames",
                    SystemClock.uptimeMillis() < deadline);
            Thread.sleep(20);
        }
    }

    /** How long a call holds the main thread, in milliseconds. */
    private static long holdOf(@NonNull Runnable call) {
        return onMain(() -> {
            long start = SystemClock.elapsedRealtimeNanos();
            call.run();
            return TimeUnit.NANOSECONDS.toMillis(SystemClock.elapsedRealtimeNanos() - start);
        });
    }

    /** Logs the holds, and fails if any was long. */
    private void assertBrief(@NonNull String call, @NonNull long[] holds) {
        long longest = 0;
        for (long hold : holds) {
            longest = Math.max(longest, hold);
        }
        Log.i(TAG, backend + " " + call + " held the main thread for "
                + Arrays.toString(holds) + " ms");
        assertTrue(backend + " " + call + " held the main thread for " + Arrays.toString(holds)
                + " ms", longest < MAX_HOLD_MILLIS);
    }

    /** The middle of the holds. */
    private static long median(@NonNull long[] holds) {
        long[] sorted = holds.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    /** How many frames detections have looked at, or 0 while they aren't on. */
    private static int analysisCount(@NonNull CameraView camera) {
        try {
            Field field = CameraView.class.getDeclaredField("mFramingAnalysis");
            field.setAccessible(true);
            FramingAnalysis analysis = (FramingAnalysis) field.get(camera);
            return analysis == null ? 0 : analysis.getAnalysisCount();
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    /** Opens the activity's camera, and waits for it to open. */
    @NonNull
    private static CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> held.set(activity.getCameraView()));
        CameraView camera = held.get();
        assertNotNull(camera);
        if (!onMain(camera::isOpen)) {
            reopen(camera);
        }
        return camera;
    }

    /** Opens a camera that is closed, and waits for it to open. */
    private static void reopen(@NonNull CameraView camera) throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        onMain(() -> {
            camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
                @Override
                public void onCameraOpened() {
                    opened.countDown();
                }

                @Override
                public void onCameraClosed() {}
            });
            camera.open();
            return null;
        });
        assertTrue("the camera did not open", opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    /** Runs work on the main thread and returns what it gives back. */
    @Nullable
    private static <T> T onMain(@NonNull java.util.concurrent.Callable<T> work) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            try {
                result.set(work.call());
            } catch (Exception error) {
                failure.set(error);
            }
        });
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
        return result.get();
    }
}
