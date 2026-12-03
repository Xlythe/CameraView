package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.ViewConfiguration;

import androidx.annotation.NonNull;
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
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The locks, the metering and the long press that locks, on the real pipeline, on each backend.
 *
 * <p>A finger held on the preview is reported once exposure and focus are held, with the reticle
 * kept up in its amber where the finger was, and a tap takes it away. Every lock and every way of
 * metering the camera offers is applied with frames still flowing.</p>
 */
@RunWith(Parameterized.class)
public final class LocksDeviceTest {
    private static final String TAG = "LocksDevice";

    private static final long TIMEOUT_SECONDS = 30;

    /** How long a held reticle is looked for after the press is reported. */
    private static final long RETICLE_MILLIS = 600;

    /** The reticle's locked colour, which the library draws by default. */
    private static final int AMBER = 0xFFFFD54F;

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

    public LocksDeviceTest(CameraView.Backend backend) {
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

    /**
     * A long press is reported once exposure and focus are held, the reticle stays up in amber
     * where the finger was, and the next tap takes it away.
     */
    @Test
    public void aLongPressLocksUntilTheNextTap() throws Exception {
        List<CameraView.Gesture> heard = new CopyOnWriteArrayList<>();
        CountDownLatch locked = new CountDownLatch(1);
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            onMain(() -> {
                camera.setGestureEnabled(CameraView.Gesture.LONG_PRESS_LOCK, true);
                camera.setOnGestureListener(gesture -> {
                    heard.add(gesture);
                    locked.countDown();
                });
            });
            int[] where = centreOnScreen(camera);

            long pressed = SystemClock.uptimeMillis();
            press(where[0], where[1], ViewConfiguration.getLongPressTimeout() + 300);
            assertTrue(backend + " never reported the long press " + heard,
                    locked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            Log.i(TAG, backend + " held exposure and focus "
                    + (SystemClock.uptimeMillis() - pressed) + " ms after the press began");
            assertEquals(List.of(CameraView.Gesture.LONG_PRESS_LOCK), heard);
            Thread.sleep(RETICLE_MILLIS);
            Bitmap held = ShownFrames.onScreen(camera);
            keep(held, "held");
            int amber = amberPixelsAround(held, where, camera);
            Log.i(TAG, backend + ": " + amber + " amber pixels round the press while held");
            assertTrue(backend + " shows no held reticle", amber > 50);
            assertTrue("the app's own lock is untouched", !onMain(camera::isExposureLocked));

            press(where[0], where[1], 40);
            Thread.sleep(1_500);
            Bitmap released = ShownFrames.onScreen(camera);
            keep(released, "released");
            int left = amberPixelsAround(released, where, camera);
            Log.i(TAG, backend + ": " + left + " amber pixels once a tap let go");
            assertTrue(backend + " kept the reticle after a tap", left < amber / 4);
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    /**
     * Every lock, and every way of metering this camera offers, is applied with the preview still
     * drawing new frames, and let go again.
     */
    @Test
    public void everyLockAndMeteringKeepsThePreviewRunning() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            onMain(() -> {
                camera.setExposureLocked(true);
                camera.setWhiteBalanceLocked(true);
                camera.setFocusLocked(true);
            });
            awaitFreshFrames(camera, "with everything held");
            for (CameraView.Metering metering : onMain(camera::getSupportedMetering)) {
                onMain(() -> camera.setMetering(metering));
                awaitFreshFrames(camera, "metering " + metering);
                assertEquals(metering, onMain(camera::getMetering));
            }
            Log.i(TAG, backend + " offers " + onMain(camera::getSupportedMetering)
                    + "; exposure lock " + onMain(camera::isExposureLockSupported)
                    + ", white balance lock " + onMain(camera::isWhiteBalanceLockSupported));
            onMain(() -> {
                camera.setExposureLocked(false);
                camera.setWhiteBalanceLocked(false);
                camera.setFocusLocked(false);
                camera.setMetering(CameraView.Metering.MATRIX);
            });
            awaitFreshFrames(camera, "with everything let go");
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    /** Opens the camera, and waits for it to say it has. */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        AtomicReference<CameraView> held = new AtomicReference<>();
        CountDownLatch opened = new CountDownLatch(1);
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            DeviceState.turnTheFlashOff(camera);
            camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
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
        assertTrue("the camera never opened on " + backend + " "
                        + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNotNull(held.get());
        // Long enough for a camera's exposure to settle before anything holds it.
        Thread.sleep(2_000);
        return held.get();
    }

    /** The middle of the view, in screen coordinates. */
    @NonNull
    private static int[] centreOnScreen(@NonNull CameraView camera) {
        return onMain(() -> {
            int[] location = new int[2];
            camera.getLocationOnScreen(location);
            return new int[] {location[0] + camera.getWidth() / 2,
                    location[1] + camera.getHeight() / 2};
        });
    }

    /** A finger down on the screen for a while, and up. */
    private static void press(int x, int y, long millis) throws InterruptedException {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        long down = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0);
        instrumentation.sendPointerSync(event);
        event.recycle();
        Thread.sleep(millis);
        event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y,
                0);
        instrumentation.sendPointerSync(event);
        event.recycle();
    }

    /** How many pixels near a point on the screen are the reticle's amber. */
    private static int amberPixelsAround(@NonNull Bitmap shown, @NonNull int[] where,
            @NonNull CameraView camera) {
        int[] location = onMain(() -> {
            int[] at = new int[2];
            camera.getLocationOnScreen(at);
            return at;
        });
        int centreX = where[0] - location[0];
        int centreY = where[1] - location[1];
        int reach = (int) (120 * camera.getResources().getDisplayMetrics().density);
        int count = 0;
        for (int y = Math.max(0, centreY - reach);
                y < Math.min(shown.getHeight(), centreY + reach); y++) {
            for (int x = Math.max(0, centreX - reach);
                    x < Math.min(shown.getWidth(), centreX + reach); x++) {
                int pixel = shown.getPixel(x, y);
                if (Math.abs(Color.red(pixel) - Color.red(AMBER)) < 30
                        && Math.abs(Color.green(pixel) - Color.green(AMBER)) < 30
                        && Math.abs(Color.blue(pixel) - Color.blue(AMBER)) < 40) {
                    count++;
                }
            }
        }
        return count;
    }

    /** Waits for the preview to draw a few new frames. */
    private void awaitFreshFrames(@NonNull CameraView camera, @NonNull String when)
            throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        long last = 0;
        int fresh = 0;
        while (fresh < 3 && SystemClock.uptimeMillis() < deadline) {
            long timestamp = onMain(() -> {
                SurfaceTexture texture = camera.asTextureView().getSurfaceTexture();
                return texture == null ? 0L : texture.getTimestamp();
            });
            if (timestamp != last) {
                last = timestamp;
                fresh++;
            }
            Thread.sleep(100);
        }
        assertTrue(backend + " stopped drawing " + when, fresh >= 3);
    }

    /** Keeps a screenshot where adb can pull it, for the record. Not keeping it fails nothing. */
    private void keep(@NonNull Bitmap frame, @NonNull String name) {
        File directory = new File(ApplicationProvider.getApplicationContext()
                .getExternalFilesDir(null), "locks");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            return;
        }
        try (FileOutputStream out = new FileOutputStream(
                new File(directory, backend + "_" + name + ".png"))) {
            frame.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException error) {
            Log.w(TAG, "Unable to keep " + name, error);
        }
    }
}
