package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Instrumentation;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * <p>A camera whose exposure doesn't follow a region, as no emulator's does, is checked another
 * way: by the region itself. The camera service reports the region each tap reached the camera
 * with, in the sensor's coordinates, whichever API sent it. Frames read straight from the camera
 * are matched against screenshots of the preview to find how the preview shows them, and each
 * region's middle is placed on the view that way. The regions have to land the right way round,
 * neither turned nor flipped against the taps, and under the finger. That needs only a scene
 * with detail, which the emulator's virtual scene has, and API 31 for the camera service.</p>
 *
 * <p>CameraX's and the old API's regions are also held to Camera2's for the same taps, where
 * Camera2 was measured with the same lens and orientation earlier in the run. Every backend's
 * preview shows a part of the sensor of the view's own shape, centred, so regions placed through
 * what each preview shows keep Camera2's proportions, though a preview that shows less of the
 * sensor spreads them less. That needs no look at the scene at all.</p>
 *
 * <p>Each lens is measured with the screen upright and turned to either side, since a lens that
 * is mirrored needs a flip where one that isn't needs a turn. The device stays where it is: only
 * the activity's orientation changes. A lens facing nothing with light and dark parts, such as a
 * back camera lying on a table, skips. {@code -e tap_lens back} or {@code front} measures just
 * one lens.</p>
 *
 * <p>Brightness is measured from screenshots held in memory, so only numbers are logged. The
 * camera's own metering is used unless {@code -e tap_metering spot} asks for spot metering at the
 * tap.</p>
 */
@RunWith(Parameterized.class)
public final class TapMeteringDeviceTest {
    private static final String TAG = "TapMeteringDevice";

    private static final long TIMEOUT_SECONDS = 30;

    /** How many cells across and down the preview is measured in. */
    private static final int GRID = 6;

    /** How long the activity is given to turn when asked to. */
    private static final long TURN_MILLIS = 10_000;

    /** How long auto-exposure is given to answer a tap. */
    private static final long METERING_MILLIS = 2_000;

    /** How long a tap's region is given to reach the camera and come back in a result. */
    private static final long REGION_MILLIS = 1_500;

    /**
     * How many screenshots of the preview, and how many frames read from the camera, are matched
     * against each other. The emulator's camera simulates a hand shaking, which moves parts of
     * its blocky scene from one look to the next and back. A screenshot matched against a frame
     * that shows the scene otherwise misjudges how much of the frame the view shows, as 45% or
     * 88% of its height where the view shows 60%. Among several of each, the pair that matches
     * best shows the scene alike.
     */
    private static final int LOOKS = 3;

    /** How long apart the screenshots of the preview are taken. */
    private static final long LOOK_MILLIS = 500;

    /** The least match between the preview and the frame that places a region on the view. */
    private static final double MATCHES = 0.7;

    /** How much better the preview must match one turn or flip of the frame than any other. */
    private static final double MATCH_MARGIN = 0.05;

    /** The furthest, in cells, a region's middle may land from the finger. */
    private static final double OFF_BY = 0.5;

    /**
     * How much more spread one way than the other a backend's regions may be against Camera2's
     * for the same taps. Regions spread over the whole of a 16:9 stream that a 20:9 screen crops
     * are 1.22 times as spread along the cropped axis, and over one that a 16:10 screen crops,
     * 1.11 times. Regions placed through each preview's crop are spread alike both ways to
     * within 1% on a Galaxy S25 Ultra, a Pixel 6 Pro and the emulator.
     */
    private static final double SPREAD_ALIKE_BY = 0.06;

    /** The least difference between the lightest and darkest middle cells worth metering. */
    private static final double CONTRAST = 40;

    /** The weakest correlation that counts as the frame following the taps at all. */
    private static final double FOLLOWS = 0.5;

    /**
     * The least the frame's brightness must move across the taps, out of 255, for the camera to
     * count as following them. A camera that meters the whole frame whatever it's asked, as the
     * emulators' do, moves it by a level or two, and noise that small can correlate with anything.
     */
    private static final double MOVES = 10;

    /**
     * The order the middle cells are tapped in, across rows and columns, so that time doesn't run
     * along any of the turns or flips.
     */
    private static final int[] ORDER = {5, 14, 0, 11, 6, 9, 3, 12, 15, 2, 8, 7, 1, 13, 10, 4};

    /**
     * Camera2's regions, in cell order, for each lens and orientation measured so far in this
     * run. Camera2 places a tap through the crop its preview shows, so these are what the other
     * backends' regions for the same taps are held to.
     */
    private static final Map<String, Rect[]> CAMERA2_REGIONS = new HashMap<>();

    /** The names of the eight turns and flips, in the order {@link #turn} numbers them. */
    private static final String[] TURNS = {"as tapped", "turned 90", "turned 180", "turned 270",
            "flipped left to right", "flipped top to bottom", "transposed", "anti-transposed"};

    @Parameterized.Parameters(name = "{0} {1}")
    public static Collection<Object[]> backendsAndLenses() {
        List<Object[]> parameters = new ArrayList<>();
        for (CameraView.Backend backend : new CameraView.Backend[] {CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X, CameraView.Backend.LEGACY}) {
            for (String lens : new String[] {"back", "front"}) {
                parameters.add(new Object[] {backend, lens});
            }
        }
        return parameters;
    }

    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    /** Whether the lens faces the user. */
    private final boolean front;

    public TapMeteringDeviceTest(CameraView.Backend backend, String lens) {
        this.backend = backend;
        this.front = "front".equals(lens);
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        String lens = InstrumentationRegistry.getArguments().getString("tap_lens");
        Assume.assumeTrue("only the " + lens + " lens is measured",
                lens == null || lens.equals(front ? "front" : "back"));
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** With the screen upright. */
    @Test
    public void aTapMetersWhereTheFingerIs() throws Exception {
        measure(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, "portrait");
    }

    /** With the screen turned onto its side. */
    @Test
    public void aTapMetersWhereTheFingerIsInLandscape() throws Exception {
        measure(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, "landscape");
    }

    /** With the screen turned onto its other side. */
    @Test
    public void aTapMetersWhereTheFingerIsInReverseLandscape() throws Exception {
        measure(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, "reverse landscape");
    }

    /** The region a tap reaches the camera with is under the finger, with the screen upright. */
    @Test
    public void aTapsRegionIsUnderTheFinger() throws Exception {
        locate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, "portrait");
    }

    /** The region a tap reaches the camera with, with the screen turned onto its side. */
    @Test
    public void aTapsRegionIsUnderTheFingerInLandscape() throws Exception {
        locate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, "landscape");
    }

    /** The region a tap reaches the camera with, with the screen turned onto its other side. */
    @Test
    public void aTapsRegionIsUnderTheFingerInReverseLandscape() throws Exception {
        locate(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, "reverse landscape");
    }

    /**
     * Taps each middle cell in turn with the activity in this orientation, reads back the region
     * each tap reached the camera with, and checks that the regions' middles land the right way
     * round and under the finger, on the preview as a person sees it.
     */
    private void locate(int orientation, @NonNull String name) throws Exception {
        String lens = (front ? "front" : "back") + " " + name;
        int middle = GRID - 2;
        Rect[] regions = new Rect[middle * middle];
        List<Bitmap> shown = new ArrayList<>();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            turn(scenario, orientation);
            CameraView camera = open(scenario, front);
            Log.i(TAG, backend + " " + lens + " regions: " + layout(camera));
            try (SentRegions sent = SentRegions.watch()) {
                Assume.assumeTrue("the camera service can't report regions here", sent != null);
                // Before the first tap, whose reticle would be drawn over the preview.
                for (int look = 0; look < LOOKS; look++) {
                    if (look > 0) {
                        Thread.sleep(LOOK_MILLIS);
                    }
                    shown.add(ShownFrames.onScreen(camera));
                }
                for (int cell : ORDER) {
                    tap(camera, 1 + cell % middle, 1 + cell / middle);
                    Thread.sleep(REGION_MILLIS);
                    regions[cell] = sent.newest();
                }
            }
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
        int reported = 0;
        for (Rect region : regions) {
            reported += region == null ? 0 : 1;
        }
        Assume.assumeTrue(backend + " " + lens + ": the camera service reported " + reported
                + " of " + regions.length + " regions", reported == regions.length);
        Log.i(TAG, backend + " " + lens + " raw regions in cell order "
                + Arrays.toString(regions));
        // Before the preview is matched, which a scene with too little detail can't be.
        holdToCamera2s(lens, regions);

        PreviewMap map = null;
        Bitmap matched = null;
        SensorFrame frame = null;
        StringBuilder matches = new StringBuilder();
        for (SensorFrame candidate : SensorFrame.capture(front, LOOKS)) {
            for (Bitmap look : shown) {
                PreviewMap found = PreviewMap.find(look, candidate);
                matches.append(String.format(Locale.US, " %.3f", found.match));
                if (map == null || found.match > map.match) {
                    map = found;
                    matched = look;
                    frame = candidate;
                }
            }
        }
        if ("true".equals(InstrumentationRegistry.getArguments().getString("keepRegionFrames"))) {
            // For a person checking the match: the preview and the frame it was matched with.
            String prefix = (backend + "_" + lens).replace(' ', '_');
            ShownFrames.save(matched, prefix + "_preview");
            ShownFrames.save(frame.toBitmap(), prefix + "_frame");
        }
        for (Bitmap look : shown) {
            look.recycle();
        }
        Log.i(TAG, backend + " " + lens + ": the preview shows " + map + "; the best of the"
                + " matches" + matches);
        Assume.assumeTrue(backend + " " + lens + ": the preview can't be matched to the frame"
                        + " with certainty, " + map,
                map.match >= MATCHES && map.match - map.nextBest >= MATCH_MARGIN);

        // Where each region's middle is on the view, against where the finger was, in cells.
        double[][] tapped = new double[regions.length][];
        double[][] landed = new double[regions.length][];
        double worst = 0;
        StringBuilder log = new StringBuilder();
        for (int i = 0; i < regions.length; i++) {
            tapped[i] = tapped(i);
            double[] centre = frame.centre(regions[i]);
            landed[i] = map.toView(centre[0], centre[1]);
            double off = Math.hypot((landed[i][0] - tapped[i][0]) * GRID,
                    (landed[i][1] - tapped[i][1]) * GRID);
            worst = Math.max(worst, off);
            log.append(String.format(Locale.US, "(%.2f,%.2f)->(%.2f,%.2f) ", tapped[i][0],
                    tapped[i][1], landed[i][0], landed[i][1]));
        }
        Landing landing = Landing.fit(tapped, landed);
        Log.i(TAG, String.format(Locale.US, "%s %s: a tap a quarter across and down reached the"
                        + " camera as %s, %s of its frame, which is %.0f%% across and %.0f%%"
                        + " down the view", backend, lens, regions[0].toShortString(),
                frame.where(regions[0]), landed[0][0] * 100, landed[0][1] * 100));
        Log.i(TAG, String.format(Locale.US, "%s %s: finger -> region on the view %s; worst %.2f"
                + " cells off; the regions land %s", backend, lens, log, worst, landing));
        assertEquals(backend + " " + lens + " turned or flipped the regions: they land "
                + landing, TURNS[0], TURNS[landing.turn]);
        assertTrue(String.format(Locale.US, "%s %s sent the camera regions up to %.2f cells from"
                        + " the finger: they land %s", backend, lens, worst, landing),
                worst <= OFF_BY);
    }

    /**
     * Holds this backend's regions to Camera2's for the same taps, if Camera2's were measured with
     * this lens and orientation earlier in the run. Camera2's regions, against the cells tapped,
     * give the map from the view to the sensor, and each region of this backend's is placed on
     * the view through it. They have to land as Camera2's do, neither turned nor flipped, and
     * spread alike across and down: by as much as Camera2's where the two previews show the same
     * part of the sensor, and less where this one's preview shows less of it, as the old API's
     * does on a Pixel 6 Pro.
     */
    private void holdToCamera2s(@NonNull String lens, @NonNull Rect[] regions) {
        if (backend == CameraView.Backend.CAMERA2) {
            CAMERA2_REGIONS.put(lens, regions);
            return;
        }
        Rect[] reference = CAMERA2_REGIONS.get(lens);
        if (reference == null) {
            Log.i(TAG, backend + " " + lens + ": Camera2 wasn't measured so earlier in this run,"
                    + " so there are no regions to hold these to");
            return;
        }
        SensorMap map = SensorMap.fit(reference);
        double[][] camera2 = new double[regions.length][];
        double[][] landed = new double[regions.length][];
        double worst = 0;
        for (int i = 0; i < regions.length; i++) {
            camera2[i] = map.toView(reference[i]);
            landed[i] = map.toView(regions[i]);
            worst = Math.max(worst, Math.hypot((landed[i][0] - camera2[i][0]) * GRID,
                    (landed[i][1] - camera2[i][1]) * GRID));
        }
        Landing landing = Landing.fit(camera2, landed);
        Log.i(TAG, String.format(Locale.US, "%s %s: against Camera2's regions for the same taps,"
                + " worst %.2f cells off; they land %s", backend, lens, worst, landing));
        assertEquals(backend + " " + lens + " turned or flipped the regions against Camera2's:"
                + " they land " + landing, TURNS[0], TURNS[landing.turn]);
        assertTrue(String.format(Locale.US, "%s %s spread the regions unlike Camera2's for the"
                        + " same taps: against Camera2's they land %s", backend, lens, landing),
                Math.abs(landing.across / landing.down - 1) <= SPREAD_ALIKE_BY);
    }

    /** Where the middle of a middle cell is, as fractions of the view across and down. */
    @NonNull
    private static double[] tapped(int cell) {
        int middle = GRID - 2;
        return new double[] {(1.5 + cell % middle) / GRID, (1.5 + cell / middle) / GRID};
    }

    /**
     * The straight map from the view to the sensor that a set of regions follows, fitted to them
     * against the middle cells tapped, and run backwards to place any region on the view.
     */
    private static final class SensorMap {
        /** How far across the sensor a step across the view moves a region, in pixels. */
        final double xAcross;

        /** How far across the sensor a step down the view moves a region. */
        final double xDown;

        /** How far down the sensor a step across the view moves a region. */
        final double yAcross;

        /** How far down the sensor a step down the view moves a region. */
        final double yDown;

        /** Where the middle of the view lands across the sensor. */
        final double xMiddle;

        /** Where the middle of the view lands down the sensor. */
        final double yMiddle;

        private SensorMap(double xAcross, double xDown, double yAcross, double yDown,
                double xMiddle, double yMiddle) {
            this.xAcross = xAcross;
            this.xDown = xDown;
            this.yAcross = yAcross;
            this.yDown = yDown;
            this.xMiddle = xMiddle;
            this.yMiddle = yMiddle;
        }

        /**
         * Fits the map to regions in cell order. The cells tapped lie on a square grid about the
         * middle of the view, so each step is fitted on its own, by least squares.
         */
        @NonNull
        static SensorMap fit(@NonNull Rect[] regions) {
            double xMiddle = 0;
            double yMiddle = 0;
            double[] sums = new double[6];
            for (int i = 0; i < regions.length; i++) {
                double across = tapped(i)[0] - 0.5;
                double down = tapped(i)[1] - 0.5;
                double x = regions[i].exactCenterX();
                double y = regions[i].exactCenterY();
                xMiddle += x / regions.length;
                yMiddle += y / regions.length;
                sums[0] += x * across;
                sums[1] += x * down;
                sums[2] += y * across;
                sums[3] += y * down;
                sums[4] += across * across;
                sums[5] += down * down;
            }
            return new SensorMap(sums[0] / sums[4], sums[1] / sums[5], sums[2] / sums[4],
                    sums[3] / sums[5], xMiddle, yMiddle);
        }

        /** Where a region's middle lands on the view, as fractions across and down. */
        @NonNull
        double[] toView(@NonNull Rect region) {
            double x = region.exactCenterX() - xMiddle;
            double y = region.exactCenterY() - yMiddle;
            double determinant = xAcross * yDown - xDown * yAcross;
            return new double[] {0.5 + (yDown * x - xDown * y) / determinant,
                    0.5 + (xAcross * y - yAcross * x) / determinant};
        }
    }

    /**
     * Where a tap's regions land against the taps: which of the eight turns and flips of the view
     * best explains them, and how far each way they are spread about its middle. Regions under
     * the finger land as tapped, 1.00 times as spread each way.
     */
    private static final class Landing {
        /** Which of {@link #TURNS} best explains where the regions landed. */
        final int turn;

        /** How spread across the regions are about the middle, against the taps so turned. */
        final double across;

        /** How spread down the regions are about the middle, against the taps so turned. */
        final double down;

        /** How far, in cells, the regions are from that on average. */
        final double residual;

        private Landing(int turn, double across, double down, double residual) {
            this.turn = turn;
            this.across = across;
            this.down = down;
            this.residual = residual;
        }

        /** Fits each turn and flip, with a spread each way, and keeps the closest. */
        @NonNull
        static Landing fit(@NonNull double[][] tapped, @NonNull double[][] landed) {
            Landing best = null;
            for (int turn = 0; turn < TURNS.length; turn++) {
                double[][] turned = new double[tapped.length][];
                double[] dot = new double[2];
                double[] square = new double[2];
                for (int i = 0; i < tapped.length; i++) {
                    turned[i] = turnPoint(tapped[i][0], tapped[i][1], turn);
                    for (int axis = 0; axis < 2; axis++) {
                        dot[axis] += (landed[i][axis] - 0.5) * (turned[i][axis] - 0.5);
                        square[axis] += (turned[i][axis] - 0.5) * (turned[i][axis] - 0.5);
                    }
                }
                double across = dot[0] / square[0];
                double down = dot[1] / square[1];
                if (across <= 0 || down <= 0) {
                    // A spread below zero is another turn or flip, which is tried in its own right.
                    continue;
                }
                double residual = 0;
                for (int i = 0; i < tapped.length; i++) {
                    residual += Math.hypot(landed[i][0] - 0.5 - across * (turned[i][0] - 0.5),
                            landed[i][1] - 0.5 - down * (turned[i][1] - 0.5)) * GRID;
                }
                residual /= tapped.length;
                if (best == null || residual < best.residual) {
                    best = new Landing(turn, across, down, residual);
                }
            }
            return best != null ? best : new Landing(0, 0, 0, Double.MAX_VALUE);
        }

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US, "%s, %.2f times as spread across and %.2f down about"
                    + " the middle (%.2f cells off that on average)", TURNS[turn], across, down,
                    residual);
        }
    }

    /** Where a point of the view, as fractions, goes under one of {@link #turn}'s turns. */
    @NonNull
    private static double[] turnPoint(double x, double y, int turn) {
        switch (turn) {
            case 1: return new double[] {1 - y, x};
            case 2: return new double[] {1 - x, 1 - y};
            case 3: return new double[] {y, 1 - x};
            case 4: return new double[] {1 - x, y};
            case 5: return new double[] {x, 1 - y};
            case 6: return new double[] {y, x};
            case 7: return new double[] {1 - y, 1 - x};
            default: return new double[] {x, y};
        }
    }

    /**
     * Taps each middle cell in turn with the activity in this orientation, and checks that the
     * frame's brightness follows the cells as tapped.
     */
    private void measure(int orientation, @NonNull String name) throws Exception {
        // No emulator's exposure follows a tap, so its sixteen taps only ever end in the
        // assumption below; the region tests prove where a tap meters there instead.
        Assume.assumeFalse("an emulator's exposure doesn't follow a tap",
                DeviceState.isEmulator());
        String lens = (front ? "front" : "back") + " " + name;
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            turn(scenario, orientation);
            CameraView camera = open(scenario, front);
            Log.i(TAG, backend + " " + lens + ": " + layout(camera));
            double[][] scene = cells(camera);
            double lightest = 0;
            double darkest = 255;
            for (int y = 1; y < GRID - 1; y++) {
                for (int x = 1; x < GRID - 1; x++) {
                    lightest = Math.max(lightest, scene[y][x]);
                    darkest = Math.min(darkest, scene[y][x]);
                }
            }
            Log.i(TAG, String.format(Locale.US, "%s %s: middle cells %.1f to %.1f", backend,
                    lens, darkest, lightest));
            Assume.assumeTrue(String.format(Locale.US, "the scene has too little contrast to"
                    + " meter on (%.1f)", lightest - darkest), lightest - darkest >= CONTRAST);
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
                            + " after each tap %s; correlation %s best: %s", backend, lens,
                    metering, darkest, lightest, Arrays.toString(round(measured)), log,
                    TURNS[best]));
            Assume.assumeTrue(backend + "'s exposure doesn't follow a tap at all",
                    range(after) >= MOVES && correlations[best] <= -FOLLOWS);
            assertEquals(backend + " " + lens + " metered somewhere other than the tap",
                    TURNS[0], TURNS[best]);
        }
    }

    /**
     * Turns the activity to an orientation, which recreates it unless it is already that way
     * round, and waits for its CameraView to be laid out so. The device itself stays where it is.
     * A large screen keeps the activity as it is from API 36, and the measurement is skipped.
     */
    private static void turn(@NonNull ActivityScenario<CameraTestActivity> scenario,
            int orientation) throws InterruptedException {
        scenario.onActivity(activity -> activity.setRequestedOrientation(orientation));
        long deadline = SystemClock.uptimeMillis() + TURN_MILLIS;
        boolean[] turned = new boolean[1];
        while (!turned[0]) {
            Assume.assumeTrue("the device doesn't turn the activity, as a large screen doesn't",
                    SystemClock.uptimeMillis() < deadline);
            Thread.sleep(200);
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                boolean wide = camera.getWidth() > camera.getHeight();
                turned[0] = activity.getRequestedOrientation() == orientation
                        && camera.getWidth() > 0
                        && wide == (orientation != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            });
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

    /** How far apart the largest and the smallest value are. */
    private static double range(@NonNull double[] values) {
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (double value : values) {
            min = Math.min(min, value);
            max = Math.max(max, value);
        }
        return max - min;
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
