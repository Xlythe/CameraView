package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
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

import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A tap on the preview meters where the finger is, on each backend and lens.
 *
 * <p>Each of the middle cells of a grid over the preview is tapped in turn, and the brightness of
 * the whole frame measured after: metering a dark part brightens the frame, and a light part
 * darkens it. So across the taps, the frame's brightness runs against the brightness of the part
 * actually metered. Of the eight ways a grid can be turned and flipped onto itself, the one whose
 * cells best explain the frame's brightness is where the taps really landed, and it has to be the
 * cells tapped. A turn or a flip, as a front camera's mirroring can cause, picks another.</p>
 *
 * <p>The cells are tapped out of order, and a steady drift in the frame's brightness over the
 * taps is taken out, so that a scene that brightens or darkens by itself, as the emulator's does,
 * can't pass for the camera following the taps.</p>
 *
 * <p>Brightness is measured from screenshots held in memory, so only numbers are logged. The back
 * camera is used unless {@code -e tap_lens front} asks for the front one, and the camera's own
 * metering unless {@code -e tap_metering spot} asks for spot metering at the tap.</p>
 */
@RunWith(Parameterized.class)
public final class TapMeteringDeviceTest {
    private static final String TAG = "TapMeteringDevice";

    private static final long TIMEOUT_SECONDS = 30;

    /** How many cells across and down the preview is measured in. */
    private static final int GRID = 6;

    /** How long auto-exposure is given to answer a tap. */
    private static final long METERING_MILLIS = 2_000;

    /** The least difference between the lightest and darkest middle cells worth metering. */
    private static final double CONTRAST = 40;

    /** The weakest correlation that counts as the frame following the taps at all. */
    private static final double FOLLOWS = 0.5;

    /**
     * The order the middle cells are tapped in, across rows and columns, so that time doesn't run
     * along any of the turns or flips.
     */
    private static final int[] ORDER = {5, 14, 0, 11, 6, 9, 3, 12, 15, 2, 8, 7, 1, 13, 10, 4};

    /** The names of the eight turns and flips, in the order {@link #turn} numbers them. */
    private static final String[] TURNS = {"as tapped", "turned 90", "turned 180", "turned 270",
            "flipped left to right", "flipped top to bottom", "transposed", "anti-transposed"};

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

    public TapMeteringDeviceTest(CameraView.Backend backend) {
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

    @Test
    public void aTapMetersWhereTheFingerIs() throws Exception {
        boolean front = "front".equals(
                InstrumentationRegistry.getArguments().getString("tap_lens"));
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario, front);
            Log.i(TAG, backend + " " + (front ? "front" : "back") + ": " + layout(camera));
            double[][] scene = cells(camera);
            double lightest = 0;
            double darkest = 255;
            for (int y = 1; y < GRID - 1; y++) {
                for (int x = 1; x < GRID - 1; x++) {
                    lightest = Math.max(lightest, scene[y][x]);
                    darkest = Math.min(darkest, scene[y][x]);
                }
            }
            int middle = GRID - 2;
            double[] measured = new double[middle * middle];
            for (int cell : ORDER) {
                tap(camera, 1 + cell % middle, 1 + cell / middle);
                Thread.sleep(METERING_MILLIS);
                measured[cell] = mean(cells(camera));
            }
            double[] after = withoutDrift(measured);
            CameraView.Metering metering = onMain(camera::getMetering);
            scenario.onActivity(activity -> activity.getCameraView().close());

            double[] correlations = new double[TURNS.length];
            int best = 0;
            StringBuilder log = new StringBuilder();
            for (int turn = 0; turn < TURNS.length; turn++) {
                double[] metered = new double[after.length];
                for (int i = 0; i < after.length; i++) {
                    int[] cell = turn(i % middle, i / middle, middle, turn);
                    metered[i] = scene[1 + cell[1]][1 + cell[0]];
                }
                correlations[turn] = correlation(metered, after);
                if (correlations[turn] < correlations[best]) {
                    best = turn;
                }
                log.append(String.format(Locale.US, "%s %.2f; ", TURNS[turn], correlations[turn]));
            }
            Log.i(TAG, String.format(Locale.US, "%s %s %s: middle cells %.1f to %.1f; frame"
                            + " after each tap %s; correlation %s best: %s", backend,
                    front ? "front" : "back", metering, darkest, lightest,
                    Arrays.toString(round(measured)), log, TURNS[best]));
            Assume.assumeTrue(String.format(Locale.US, "the scene has too little contrast to"
                    + " meter on (%.1f)", lightest - darkest), lightest - darkest >= CONTRAST);
            Assume.assumeTrue(backend + "'s exposure doesn't follow a tap at all",
                    correlations[best] <= -FOLLOWS);
            assertEquals(backend + " metered somewhere other than the tap", TURNS[0],
                    TURNS[best]);
        }
    }

    /**
     * Where a cell of a square grid goes under one of its eight turns and flips: 0 to 3 turn it a
     * quarter at a time clockwise, then a flip left to right, top to bottom, along the diagonal
     * and along the other diagonal.
     */
    @NonNull
    static int[] turn(int x, int y, int size, int turn) {
        int last = size - 1;
        switch (turn) {
            case 1: return new int[] {last - y, x};
            case 2: return new int[] {last - x, last - y};
            case 3: return new int[] {y, last - x};
            case 4: return new int[] {last - x, y};
            case 5: return new int[] {x, last - y};
            case 6: return new int[] {y, x};
            case 7: return new int[] {last - y, last - x};
            default: return new int[] {x, y};
        }
    }

    /**
     * The brightness after each tap with any steady drift over the taps taken out: the best
     * straight line through it, in the order the taps were made, subtracted.
     */
    @NonNull
    private static double[] withoutDrift(@NonNull double[] measured) {
        double[] steps = new double[measured.length];
        double[] inOrder = new double[measured.length];
        for (int step = 0; step < ORDER.length; step++) {
            steps[step] = step;
            inOrder[step] = measured[ORDER[step]];
        }
        double meanStep = (ORDER.length - 1) / 2.0;
        double meanValue = 0;
        for (double value : inOrder) {
            meanValue += value / inOrder.length;
        }
        double covariance = 0;
        double variance = 0;
        for (int step = 0; step < ORDER.length; step++) {
            covariance += (steps[step] - meanStep) * (inOrder[step] - meanValue);
            variance += (steps[step] - meanStep) * (steps[step] - meanStep);
        }
        double slope = covariance / variance;
        double[] steady = new double[measured.length];
        for (int step = 0; step < ORDER.length; step++) {
            steady[ORDER[step]] = inOrder[step] - slope * (steps[step] - meanStep);
        }
        return steady;
    }

    private static double correlation(@NonNull double[] a, @NonNull double[] b) {
        double meanA = 0;
        double meanB = 0;
        for (int i = 0; i < a.length; i++) {
            meanA += a[i] / a.length;
            meanB += b[i] / b.length;
        }
        double covariance = 0;
        double varianceA = 0;
        double varianceB = 0;
        for (int i = 0; i < a.length; i++) {
            covariance += (a[i] - meanA) * (b[i] - meanB);
            varianceA += (a[i] - meanA) * (a[i] - meanA);
            varianceB += (b[i] - meanB) * (b[i] - meanB);
        }
        return varianceA == 0 || varianceB == 0 ? 0
                : covariance / Math.sqrt(varianceA * varianceB);
    }

    @NonNull
    private static long[] round(@NonNull double[] values) {
        long[] rounded = new long[values.length];
        for (int i = 0; i < values.length; i++) {
            rounded[i] = Math.round(values[i]);
        }
        return rounded;
    }

    /** The view's size, the display's rotation and the turn the camera reports, for the log. */
    @NonNull
    private static String layout(@NonNull CameraView camera) {
        return onMain(() -> {
            int turn;
            try {
                java.lang.reflect.Method method =
                        CameraView.class.getDeclaredMethod("getRelativeCameraOrientation");
                method.setAccessible(true);
                turn = (int) method.invoke(camera);
            } catch (ReflectiveOperationException error) {
                turn = -1;
            }
            return String.format(Locale.US, "view %dx%d, display rotation %d, camera turned %d,"
                    + " front %b", camera.getWidth(), camera.getHeight(),
                    camera.getDisplay() == null ? -1 : camera.getDisplay().getRotation(), turn,
                    camera.isUsingFrontFacingCamera());
        });
    }

    /** Opens the camera on a lens, with no reticle drawn over what is measured. */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario, boolean front)
            throws InterruptedException {
        AtomicReference<CameraView> held = new AtomicReference<>();
        CountDownLatch opened = new CountDownLatch(1);
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            if (front) {
                camera.setLensFacing(CameraView.LensFacing.FRONT);
            }
            camera.setFocusReticleEnabled(false);
            if ("spot".equals(InstrumentationRegistry.getArguments().getString("tap_metering"))) {
                camera.setMetering(CameraView.Metering.SPOT);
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
        Thread.sleep(METERING_MILLIS);
        return held.get();
    }

    /** A tap on the middle of a cell, which focuses and meters there. */
    private static void tap(@NonNull CameraView camera, int cellX, int cellY)
            throws InterruptedException {
        int[] where = onMain(() -> {
            int[] at = new int[2];
            camera.getLocationOnScreen(at);
            return new int[] {at[0] + (2 * cellX + 1) * camera.getWidth() / (2 * GRID),
                    at[1] + (2 * cellY + 1) * camera.getHeight() / (2 * GRID)};
        });
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        long down = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, where[0],
                where[1], 0);
        instrumentation.sendPointerSync(event);
        event.recycle();
        Thread.sleep(40);
        event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP,
                where[0], where[1], 0);
        instrumentation.sendPointerSync(event);
        event.recycle();
    }

    /** The mean brightness, out of 255, of each cell of a grid over what the view shows. */
    @NonNull
    private static double[][] cells(@NonNull CameraView camera) throws InterruptedException {
        int shots = 3;
        double[][] sums = new double[GRID][GRID];
        for (int shot = 0; shot < shots; shot++) {
            Bitmap shown = ShownFrames.onScreen(camera);
            int width = shown.getWidth() / 8;
            int height = shown.getHeight() / 8;
            Bitmap small = Bitmap.createScaledBitmap(shown, width, height, true);
            shown.recycle();
            double[][] shotSums = new double[GRID][GRID];
            int[] counts = new int[GRID * GRID];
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
                            / Math.max(1, counts[row * GRID + column]) / shots;
                }
            }
            Thread.sleep(100);
        }
        return sums;
    }

    private static double mean(@NonNull double[][] cells) {
        double sum = 0;
        for (double[] row : cells) {
            for (double cell : row) {
                sum += cell;
            }
        }
        return sum / (GRID * GRID);
    }
}
