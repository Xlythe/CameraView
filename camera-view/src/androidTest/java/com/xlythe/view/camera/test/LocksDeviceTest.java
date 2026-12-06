package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Point;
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
import org.junit.Assume;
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
import java.util.Locale;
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
 *
 * <p>On a camera whose scene has light and dark parts, metering on a dark part brightens the
 * frame and on a light part darkens it, and a held exposure stays put while the metering moves.
 * Brightness is measured from screenshots held in memory, so only numbers are logged; pass
 * {@code -e keepScreenshots true} to keep the reticle's screenshots for the record. The back
 * camera is used unless {@code -e locks_lens front} asks for the front one, for a device whose
 * back camera faces a table.</p>
 */
@RunWith(Parameterized.class)
public final class LocksDeviceTest {
    private static final String TAG = "LocksDevice";

    private static final long TIMEOUT_SECONDS = 30;

    /** How long a held reticle is looked for after the press is reported. */
    private static final long RETICLE_MILLIS = 600;

    /** The reticle's locked colour, which the library draws by default. */
    private static final int AMBER = 0xFFFFD54F;

    /** How many cells across and down the view's brightness is measured in. */
    private static final int GRID = 6;

    /** Screenshots averaged into one measure of brightness, against flicker. */
    private static final int SHOTS = 6;

    /** How long auto-exposure is given to answer a change of metering. */
    private static final long METERING_MILLIS = 2_500;

    /** The least difference between the lightest and darkest cells worth metering between. */
    private static final double CONTRAST = 40;

    /** The least change of brightness, out of 255, taken as the exposure having moved. */
    private static final double MOVED = 8;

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

    /**
     * A held exposure stays put while metering on a part of the scene lighter or darker than the
     * rest would move it, and moves once it is let go.
     */
    @Test
    public void aHeldExposureStaysPutWhileTheMeteringMoves() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Assume.assumeTrue(backend + " cannot hold its exposure",
                    onMain(camera::isExposureLockSupported));
            Assume.assumeTrue(backend + " cannot spot meter",
                    onMain(camera::getSupportedMetering).contains(CameraView.Metering.SPOT));
            double[][] scene = cells(camera);
            Point target = farthestFromTheMean(scene);
            boolean[][] skipped = around(target);
            double contrast = Math.abs(scene[target.y][target.x] - mean(scene, skipped));
            double before = mean(scene, skipped);

            onMain(() -> camera.setExposureLocked(true));
            Thread.sleep(1_000);
            double locked = mean(cells(camera), skipped);
            onMain(() -> camera.setMetering(CameraView.Metering.SPOT));
            tap(camera, target);
            Thread.sleep(METERING_MILLIS);
            double held = mean(cells(camera), skipped);
            onMain(() -> camera.setExposureLocked(false));
            Thread.sleep(METERING_MILLIS);
            double released = mean(cells(camera), skipped);

            Log.i(TAG, String.format(Locale.US, "%s hold: spot cell %d,%d at %.1f; the rest at"
                            + " %.1f before, %.1f locked, %.1f spot metered while held, %.1f let"
                            + " go", backend, target.x, target.y, scene[target.y][target.x],
                    before, locked, held, released));
            onMain(() -> camera.setMetering(CameraView.Metering.MATRIX));
            scenario.onActivity(activity -> activity.getCameraView().close());

            Assume.assumeTrue(String.format(Locale.US, "the scene has too little contrast to"
                    + " meter on (%.1f)", contrast), contrast >= CONTRAST / 2);
            Assume.assumeTrue(String.format(Locale.US, "%s's exposure did not move for the spot"
                            + " once let go (%.1f to %.1f)", backend, held, released),
                    Math.abs(released - held) >= MOVED);
            assertTrue(String.format(Locale.US, "%s's held exposure moved %.1f, against %.1f once"
                            + " let go", backend, held - locked, released - held),
                    Math.abs(held - locked) <= Math.abs(released - held) / 4);
        }
    }

    /**
     * Spot metering on the darkest part of the scene exposes brighter than on the lightest, on a
     * camera that meters where it is asked: one where the two expose alike ignores where it is
     * asked. Both, like centre weighting, are logged against the camera's own metering.
     */
    @Test
    public void meteringMovesTheExposure() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Assume.assumeTrue(backend + " cannot spot meter",
                    onMain(camera::getSupportedMetering).contains(CameraView.Metering.SPOT));
            double[][] scene = cells(camera);
            Point darkest = extreme(scene, -1);
            Point lightest = extreme(scene, 1);
            boolean[][] skipped = around(darkest);
            boolean[][] alsoSkipped = around(lightest);
            for (int y = 0; y < GRID; y++) {
                for (int x = 0; x < GRID; x++) {
                    skipped[y][x] |= alsoSkipped[y][x];
                }
            }
            double matrix = mean(scene, skipped);
            double middle = middle(scene);
            double contrast = scene[lightest.y][lightest.x] - scene[darkest.y][darkest.x];

            double centre = Double.NaN;
            if (onMain(camera::getSupportedMetering)
                    .contains(CameraView.Metering.CENTER_WEIGHTED)) {
                onMain(() -> camera.setMetering(CameraView.Metering.CENTER_WEIGHTED));
                Thread.sleep(METERING_MILLIS);
                centre = mean(cells(camera), skipped);
            }
            onMain(() -> camera.setMetering(CameraView.Metering.SPOT));
            tap(camera, darkest);
            Thread.sleep(METERING_MILLIS);
            double onDark = mean(cells(camera), skipped);
            tap(camera, lightest);
            Thread.sleep(METERING_MILLIS);
            double onLight = mean(cells(camera), skipped);

            Log.i(TAG, String.format(Locale.US, "%s metering: darkest cell %d,%d at %.1f,"
                            + " lightest %d,%d at %.1f, middle %.1f; matrix %.1f, centre-weighted"
                            + " %.1f, spot on the dark %.1f, spot on the light %.1f", backend,
                    darkest.x, darkest.y, scene[darkest.y][darkest.x], lightest.x, lightest.y,
                    scene[lightest.y][lightest.x], middle, matrix, centre, onDark, onLight));
            onMain(() -> camera.setMetering(CameraView.Metering.MATRIX));
            scenario.onActivity(activity -> activity.getCameraView().close());

            Assume.assumeTrue(String.format(Locale.US, "the scene has too little contrast to"
                    + " meter on (%.1f)", contrast), contrast >= CONTRAST);
            // The emulator's camera, for one, meters the whole frame whatever it is asked. The two
            // spots are compared with each other, not with the camera's own metering read first:
            // after some tests the API 28 emulator's camera opens about 7% darker and stays there
            // until a spot is metered, however long it is given, which looked like a spot that
            // moved the exposure.
            Assume.assumeTrue(backend + "'s camera ignores where it is asked to meter",
                    Math.abs(onDark - onLight) >= MOVED);
            assertTrue(String.format(Locale.US, "%s exposed no brighter spot metering the dark"
                            + " (%.1f) than the light (%.1f)", backend, onDark, onLight),
                    onDark - onLight >= MOVED);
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
            if ("front".equals(InstrumentationRegistry.getArguments().getString("locks_lens"))) {
                camera.setLensFacing(CameraView.LensFacing.FRONT);
            }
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

    /**
     * The mean brightness, out of 255, of each cell of a grid over what the view shows, averaged
     * over a few screenshots. The screenshots stay in memory.
     */
    @NonNull
    private static double[][] cells(@NonNull CameraView camera) throws InterruptedException {
        double[][] sums = new double[GRID][GRID];
        for (int shot = 0; shot < SHOTS; shot++) {
            Bitmap shown = ShownFrames.onScreen(camera);
            int width = shown.getWidth() / 8;
            int height = shown.getHeight() / 8;
            Bitmap small = Bitmap.createScaledBitmap(shown, width, height, true);
            shown.recycle();
            int[] counts = new int[GRID * GRID];
            double[][] shotSums = new double[GRID][GRID];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int pixel = small.getPixel(x, y);
                    int row = y * GRID / height;
                    int column = x * GRID / width;
                    shotSums[row][column] += 0.299 * Color.red(pixel)
                            + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel);
                    counts[row * GRID + column]++;
                }
            }
            small.recycle();
            for (int row = 0; row < GRID; row++) {
                for (int column = 0; column < GRID; column++) {
                    sums[row][column] += shotSums[row][column]
                            / Math.max(1, counts[row * GRID + column]) / SHOTS;
                }
            }
            Thread.sleep(150);
        }
        return sums;
    }

    /** The mean of the cells not skipped. */
    private static double mean(@NonNull double[][] cells, @NonNull boolean[][] skipped) {
        double sum = 0;
        int count = 0;
        for (int y = 0; y < GRID; y++) {
            for (int x = 0; x < GRID; x++) {
                if (!skipped[y][x]) {
                    sum += cells[y][x];
                    count++;
                }
            }
        }
        return sum / Math.max(1, count);
    }

    /** The mean of the middle four cells, which centre weighting favours. */
    private static double middle(@NonNull double[][] cells) {
        int half = GRID / 2;
        return (cells[half - 1][half - 1] + cells[half - 1][half] + cells[half][half - 1]
                + cells[half][half]) / 4;
    }

    /**
     * The darkest (-1) or lightest (1) cell away from the edges, where a spot fits whole and the
     * reticle drawn on tapping it stays within the cells around it.
     */
    @NonNull
    private static Point extreme(@NonNull double[][] cells, int sign) {
        Point best = new Point(1, 1);
        for (int y = 1; y < GRID - 1; y++) {
            for (int x = 1; x < GRID - 1; x++) {
                if (sign * (cells[y][x] - cells[best.y][best.x]) > 0) {
                    best.set(x, y);
                }
            }
        }
        return best;
    }

    /** Whichever of the darkest and lightest cells is farther from the rest of the scene. */
    @NonNull
    private static Point farthestFromTheMean(@NonNull double[][] cells) {
        Point darkest = extreme(cells, -1);
        Point lightest = extreme(cells, 1);
        double fromDark = Math.abs(cells[darkest.y][darkest.x] - mean(cells, around(darkest)));
        double fromLight = Math.abs(cells[lightest.y][lightest.x] - mean(cells, around(lightest)));
        return fromDark > fromLight ? darkest : lightest;
    }

    /**
     * A cell and those around it, left out of a measure of brightness so the reticle drawn on
     * tapping it, and the metered part itself, don't count.
     */
    @NonNull
    private static boolean[][] around(@NonNull Point cell) {
        boolean[][] skipped = new boolean[GRID][GRID];
        for (int y = Math.max(0, cell.y - 1); y <= Math.min(GRID - 1, cell.y + 1); y++) {
            for (int x = Math.max(0, cell.x - 1); x <= Math.min(GRID - 1, cell.x + 1); x++) {
                skipped[y][x] = true;
            }
        }
        return skipped;
    }

    /** A tap on the middle of a cell, which focuses and meters there. */
    private static void tap(@NonNull CameraView camera, @NonNull Point cell)
            throws InterruptedException {
        int[] where = onMain(() -> {
            int[] at = new int[2];
            camera.getLocationOnScreen(at);
            return new int[] {at[0] + (2 * cell.x + 1) * camera.getWidth() / (2 * GRID),
                    at[1] + (2 * cell.y + 1) * camera.getHeight() / (2 * GRID)};
        });
        press(where[0], where[1], 40);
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

    /**
     * Keeps a screenshot where adb can pull it, for the record, when {@code -e keepScreenshots
     * true} asks. Not keeping it fails nothing.
     */
    private void keep(@NonNull Bitmap frame, @NonNull String name) {
        if (!"true".equals(InstrumentationRegistry.getArguments().getString("keepScreenshots"))) {
            return;
        }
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
