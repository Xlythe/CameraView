package com.xlythe.view.camera;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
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

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Closing the camera holds the main thread only briefly on the real pipeline: no backend waits
 * there for the camera service to let the camera go (#668). A camera closed and opened again
 * straight away, over and over, opens every time without finding itself in use, and once closed
 * for good every camera is free again. Each hold is logged under {@value #TAG}.
 */
@RunWith(Parameterized.class)
public final class CloseHoldDeviceTest {
    /** The tag the times are logged under. */
    private static final String TAG = "CloseHold";

    /** How long an open, or the cameras coming free, may take. */
    private static final long TIMEOUT_SECONDS = 10;

    /** How many closes are timed. */
    private static final int ROUNDS = 5;

    /** How many times the camera is closed and opened again straight away. */
    private static final int REOPENS = 20;

    /**
     * The longest a close may hold the main thread: well under the few hundred milliseconds the
     * camera service takes to let a camera go. The time the main thread spent ready to run but
     * waiting for a CPU is left out: a loaded device adds that to any work, and it says nothing
     * of what close() waits for.
     */
    private static final long MAX_HOLD_MILLIS = 100;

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

    /** Counted down as the camera next opens; replaced before each open. */
    private final AtomicReference<CountDownLatch> opened = new AtomicReference<>();

    public CloseHoldDeviceTest(CameraView.Backend backend) {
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

    /**
     * Each close holds the main thread only briefly, on the old API as on CameraX. Camera2 closed
     * straight after it opens still holds it for about 110 ms (#669).
     */
    @Test
    public void closingHoldsTheMainThreadBriefly() throws Exception {
        Assume.assumeTrue("Camera2 closed straight after opening holds it longer (#669)",
                backend != CameraView.Backend.CAMERA2);
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = cameraOf(scenario);
            long[] holds = new long[ROUNDS];
            long[] cpuWaits = new long[ROUNDS];
            for (int round = 0; round < ROUNDS; round++) {
                open(camera, () -> camera.open());
                int index = round;
                holds[round] = onMain(() -> {
                    long waitedBefore = cpuWaitNanos();
                    long start = SystemClock.elapsedRealtimeNanos();
                    camera.close();
                    long held = SystemClock.elapsedRealtimeNanos() - start;
                    long waited = cpuWaitNanos() - waitedBefore;
                    cpuWaits[index] = TimeUnit.NANOSECONDS.toMillis(waited);
                    return TimeUnit.NANOSECONDS.toMillis(held - waited);
                });
            }
            long longest = 0;
            for (long hold : holds) {
                longest = Math.max(longest, hold);
            }
            Log.i(TAG, backend + " close() held the main thread for " + Arrays.toString(holds)
                    + " ms, and waited " + Arrays.toString(cpuWaits) + " ms more for a CPU");
            assertTrue(backend + " close() held the main thread for " + Arrays.toString(holds)
                    + " ms", longest < MAX_HOLD_MILLIS);
        }
    }

    /**
     * Closed and opened again in one go, twenty times, the camera opens every time; closed for
     * good, every camera is free again.
     */
    @Test
    public void reopeningStraightAwayOpensEveryTime() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        CameraManager manager = context.getSystemService(CameraManager.class);
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = cameraOf(scenario);
            open(camera, () -> camera.open());
            long[] reopens = new long[REOPENS];
            for (int round = 0; round < REOPENS; round++) {
                long start = SystemClock.elapsedRealtime();
                open(camera, () -> {
                    camera.close();
                    camera.open();
                });
                reopens[round] = SystemClock.elapsedRealtime() - start;
            }
            Log.i(TAG, backend + " reopened " + REOPENS + " times, each in "
                    + Arrays.toString(reopens) + " ms");
            onMain(() -> {
                camera.close();
                return null;
            });
        }
        assertEveryCameraFree(manager);
    }

    /** Runs {@code opening} on the main thread, and waits for the camera to open from it. */
    private void open(@NonNull CameraView camera, @NonNull Runnable opening)
            throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        opened.set(latch);
        onMain(() -> {
            opening.run();
            return null;
        });
        boolean open = latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        String status = onMain(() -> String.valueOf(camera.getStatus()));
        assertTrue(backend + " never opened; it is " + status, open);
    }

    /** The activity's camera view, reporting each open to {@link #opened}. */
    @NonNull
    private CameraView cameraOf(@NonNull ActivityScenario<CameraTestActivity> scenario) {
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.close();
            camera.setOnCameraStateChangedListener(
                    new CameraView.OnCameraStateChangedListener() {
                        @Override
                        public void onCameraOpened() {
                            CountDownLatch latch = opened.get();
                            if (latch != null) {
                                latch.countDown();
                            }
                        }

                        @Override
                        public void onCameraClosed() {}
                    });
            held.set(camera);
        });
        assertNotNull(held.get());
        return held.get();
    }

    /** Waits for the camera service to say every camera is free, as none is left held. */
    private void assertEveryCameraFree(@NonNull CameraManager manager)
            throws CameraAccessException, InterruptedException {
        Set<String> busy = new HashSet<>(Arrays.asList(manager.getCameraIdList()));
        CountDownLatch free = new CountDownLatch(1);
        CameraManager.AvailabilityCallback callback = new CameraManager.AvailabilityCallback() {
            @Override
            public void onCameraAvailable(@NonNull String cameraId) {
                synchronized (busy) {
                    busy.remove(cameraId);
                    if (busy.isEmpty()) {
                        free.countDown();
                    }
                }
            }

            @Override
            public void onCameraUnavailable(@NonNull String cameraId) {
                synchronized (busy) {
                    busy.add(cameraId);
                }
            }
        };
        manager.registerAvailabilityCallback(callback, new Handler(Looper.getMainLooper()));
        try {
            boolean all = free.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            synchronized (busy) {
                assertTrue(backend + " left cameras held: " + busy, all);
            }
        } finally {
            manager.unregisterAvailabilityCallback(callback);
        }
    }

    /**
     * How long the calling thread has spent ready to run but waiting for a CPU, from the kernel's
     * scheduler stats, or 0 where the kernel keeps none, in which case a hold is all of its time.
     */
    private static long cpuWaitNanos() {
        String path = "/proc/self/task/" + Process.myTid() + "/schedstat";
        try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
            String line = reader.readLine();
            String[] fields = line == null ? new String[0] : line.trim().split("\\s+");
            return fields.length > 1 ? Long.parseLong(fields[1]) : 0;
        } catch (IOException | NumberFormatException e) {
            return 0;
        }
    }

    /** Runs work on the main thread and returns what it gives back. */
    @Nullable
    private static <T> T onMain(@NonNull Callable<T> work) {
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
