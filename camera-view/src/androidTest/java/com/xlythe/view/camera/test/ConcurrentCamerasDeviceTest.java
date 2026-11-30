package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.BitmapFactory;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Two CameraViews, the back camera full screen and the front one in a corner, as an app showing
 * both would lay them out.
 *
 * <p>Where the device lists its back and front cameras as able to stream together, both views
 * stream, and each takes a picture. Where it does not, or the backend is the old camera API, the
 * second view opens as it always has: the camera service gives it the camera or refuses it, and
 * a refused one is tried again for a while before the view gives up. Either way the first keeps
 * its own sizes. It keeps streaming too, except on CameraX: there, as in 3.0.0, one view's
 * camera streams at a time outside a concurrent bind. The newest view's lifecycle suspends the
 * older one's use cases, and the older one streams again once the newer one closes.</p>
 */
@RunWith(Parameterized.class)
public final class ConcurrentCamerasDeviceTest {
    private static final String TAG = "ConcurrentCameras";

    private static final long TIMEOUT_SECONDS = 30;

    /** Long enough for both previews to have drawn several frames each. */
    private static final long STREAM_MILLIS = 2_000;

    /**
     * How soon a view that cannot open beside the other must say so: well inside the two seconds
     * a busy camera is tried for.
     */
    private static final long RETRIED_FOR_AT_LEAST_MILLIS = 1_000;

    /**
     * The most new frames a suspended preview may show in {@link #STREAM_MILLIS}: the ones
     * already on their way when it was suspended.
     */
    private static final int STALLED_FRAMES = 2;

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

    public ConcurrentCamerasDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** Whether this device lists a back and a front camera that can stream together. */
    private static boolean deviceStreamsBackAndFront() throws CameraAccessException {
        if (Build.VERSION.SDK_INT < 30) {
            return false;
        }
        Context context = ApplicationProvider.getApplicationContext();
        CameraManager manager = context.getSystemService(CameraManager.class);
        for (Set<String> set : manager.getConcurrentCameraIds()) {
            boolean back = false;
            boolean front = false;
            for (String id : set) {
                Integer facing = manager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING);
                back |= facing != null && facing == CameraCharacteristics.LENS_FACING_BACK;
                front |= facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
            }
            if (back && front) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void theFrontCameraStreamsBesideTheBackOrIsTurnedAwayAtOnce() throws Exception {
        boolean together = backend != CameraView.Backend.LEGACY && deviceStreamsBackAndFront();
        Log.i(TAG, backend + ": the device " + (together ? "lists" : "does not list")
                + " its back and front cameras as streaming together");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            AtomicReference<CameraView> backView = new AtomicReference<>();
            AtomicReference<CameraView> frontView = new AtomicReference<>();
            try {
                runBesideEachOther(scenario, together, backView, frontView);
            } finally {
                // Closed even after a failure, so the activity never goes with a camera open.
                scenario.onActivity(activity -> {
                    if (frontView.get() != null) {
                        frontView.get().close();
                    }
                    if (backView.get() != null) {
                        backView.get().close();
                    }
                });
            }
        }
    }

    /** Opens the back camera, then the front beside it, and checks both as the device allows. */
    private void runBesideEachOther(@NonNull ActivityScenario<CameraTestActivity> scenario,
            boolean together, @NonNull AtomicReference<CameraView> backView,
            @NonNull AtomicReference<CameraView> frontView) throws Exception {
        CountDownLatch backOpened = new CountDownLatch(1);
        CountDownLatch frontOpened = new CountDownLatch(1);
        scenario.onActivity(activity -> {
            CameraView back = activity.getCameraView();
            backView.set(back);
            DeviceState.turnTheFlashOff(back);
            back.setShutterSoundEnabled(false);
            back.setOnCameraStateChangedListener(opened(backOpened));
            if (back.isOpen()) {
                backOpened.countDown();
            } else {
                back.open();
            }
        });
        assertTrue("the back camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                backOpened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        // A device with no front camera would open its only one for the "front" view, which
        // evicts the back's: CI's managed emulators have none.
        AtomicBoolean hasFront = new AtomicBoolean();
        scenario.onActivity(activity -> hasFront.set(backView.get().hasFrontFacingCamera()));
        Assume.assumeTrue("this device has no front camera", hasFront.get());

        long[] askedAt = new long[1];
        scenario.onActivity(activity -> {
            CameraView front = new CameraView(activity);
            frontView.set(front);
            int side = activity.getResources().getDisplayMetrics().widthPixels / 3;
            activity.addContentView(front, new FrameLayout.LayoutParams(
                    side, side * 4 / 3, Gravity.TOP | Gravity.END));
            front.setLensFacing(CameraView.LensFacing.FRONT);
            DeviceState.turnTheFlashOff(front);
            front.setShutterSoundEnabled(false);
            front.setOnCameraStateChangedListener(opened(frontOpened));
            askedAt[0] = SystemClock.uptimeMillis();
            front.open();
        });

        CameraView back = backView.get();
        CameraView front = frontView.get();
        if (together) {
            assertTrue("the front camera did not open beside the back one",
                    frontOpened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertStreams(back, "back");
            assertStreams(front, "front");
            assertTakesAPicture(scenario, back, "back");
            assertTakesAPicture(scenario, front, "front");
            assertStreams(back, "back, after both pictures");
            assertStreams(front, "front, after both pictures");
        } else {
            String status = waitForStatus(front, "OPEN", "ERROR");
            long after = SystemClock.uptimeMillis() - askedAt[0];
            Log.i(TAG, backend + ": the camera service " + ("OPEN".equals(status)
                    ? "gave the front camera too" : "refused the front camera")
                    + ", " + after + " ms after it was asked for");
            if ("ERROR".equals(status)) {
                assertTrue("a refused camera is tried again before the view gives up, but"
                        + " it gave up after " + after + " ms",
                        after >= RETRIED_FOR_AT_LEAST_MILLIS);
            }
            if ("OPEN".equals(status) && backend == CameraView.Backend.CAMERA_X) {
                // CameraX streams one lifecycle at a time outside a concurrent bind.
                assertTrue("the back preview kept streaming while the front held CameraX",
                        framesIn(back, "back, beside the front") <= STALLED_FRAMES);
                scenario.onActivity(activity -> frontView.get().close());
                assertStreams(back, "back, once the front closed");
            } else {
                assertStreams(back, "back, beside a front camera opened as ever");
            }
        }
    }

    @NonNull
    private static CameraView.OnCameraStateChangedListener opened(@NonNull CountDownLatch latch) {
        return new CameraView.OnCameraStateChangedListener() {
            @Override public void onCameraOpened() {
                latch.countDown();
            }

            @Override public void onCameraClosed() {}
        };
    }

    /** Asserts that a view's preview draws new frames. */
    private static void assertStreams(@NonNull CameraView view, @NonNull String which)
            throws InterruptedException {
        assertTrue("the " + which + " preview stopped", framesIn(view, which) >= 3);
    }

    /** How many new frames a view's preview draws in a while, which it logs. */
    private static int framesIn(@NonNull CameraView view, @NonNull String which)
            throws InterruptedException {
        long first = timestamp(view);
        int changes = 0;
        long last = first;
        long deadline = SystemClock.uptimeMillis() + STREAM_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(50);
            long now = timestamp(view);
            if (now != last) {
                changes++;
                last = now;
            }
        }
        Log.i(TAG, String.format(Locale.US, "%s preview: %d new frames seen in %d ms",
                which, changes, STREAM_MILLIS));
        return changes;
    }

    private static long timestamp(@NonNull CameraView view) {
        long[] timestamp = new long[1];
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            SurfaceTexture texture = view.asTextureView().getSurfaceTexture();
            timestamp[0] = texture == null ? 0 : texture.getTimestamp();
        });
        return timestamp[0];
    }

    private static void assertTakesAPicture(
            @NonNull ActivityScenario<CameraTestActivity> scenario, @NonNull CameraView view,
            @NonNull String which) throws Exception {
        File file = File.createTempFile(which, ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        CountDownLatch captured = new CountDownLatch(1);
        AtomicReference<String> failure = new AtomicReference<>();
        scenario.onActivity(activity -> {
            view.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                @Override public void onImageConfirmation() {}

                @Override public void onImageCaptured(File saved) {
                    captured.countDown();
                }

                @Override public void onFailure() {
                    failure.set("the " + which + " picture failed");
                    captured.countDown();
                }
            });
            view.takePicture(file);
        });
        assertTrue("the " + which + " picture never reported",
                captured.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(null, failure.get());
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        Log.i(TAG, String.format(Locale.US, "%s picture: %dx%d, %d bytes", which,
                bounds.outWidth, bounds.outHeight, file.length()));
        assertTrue("the " + which + " picture is not an image", bounds.outWidth > 0);
        if (!file.delete()) {
            file.deleteOnExit();
        }
    }

    /** Waits for a view to reach one of some statuses, and says which. */
    @NonNull
    private static String waitForStatus(@NonNull CameraView view, @NonNull String... statuses)
            throws Exception {
        Method getStatus = CameraView.class.getDeclaredMethod("getStatus");
        getStatus.setAccessible(true);
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (SystemClock.uptimeMillis() < deadline) {
            Object current = getStatus.invoke(view);
            assertNotNull(current);
            for (String status : statuses) {
                if (status.equals(current.toString())) {
                    return status;
                }
            }
            Thread.sleep(10);
        }
        throw new AssertionError("the view never reached " + java.util.Arrays.toString(statuses));
    }
}
