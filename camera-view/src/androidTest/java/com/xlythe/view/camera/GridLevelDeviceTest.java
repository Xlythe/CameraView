package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.util.Log;
import android.view.View;

import androidx.annotation.NonNull;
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

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The grid and the level over a real preview, on each backend.
 *
 * <p>The grid is found by difference: the same preview with and without it, whose columns and
 * rows differ only where the lines are. The level is fed readings of up directly, as the
 * sensors would, so the test knows what it should show: lit, the line on the marks, while
 * level; the middle of the ladder lit while pointing level, tilted or not; the line in its
 * ordinary colour and the dash nearest the pitch in the guide colour once tilted and pointing
 * down; the dot where straight down is pointing at a table, lit in the target flat; then
 * nothing once the phone leans halfway. Whether the real sensor reaches it is checked
 * separately, by its listening while shown and not once the activity is in the background.</p>
 */
@RunWith(Parameterized.class)
public final class GridLevelDeviceTest {
    private static final String TAG = "GridLevelTest";

    private static final long TIMEOUT_SECONDS = 30;

    /** Long enough for the preview to settle before frames are compared. */
    private static final long SETTLE_MILLIS = 2_000;

    /** Long enough for the level to have eased into place, faded in or out, and been drawn. */
    private static final long FADE_MILLIS = 600;

    /**
     * How many times the grid is turned off and on to be found. A line is where the grid is every
     * time, while something moving in the scene is somewhere else each time.
     */
    private static final int SHOWINGS = 3;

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

    public GridLevelDeviceTest(CameraView.Backend backend) {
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

    /** The grid's lines fall on the thirds of the preview, both ways, and nowhere else. */
    @Test
    public void theGridDividesThePreviewIntoThirds() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Thread.sleep(SETTLE_MILLIS);
            // Something moving in the scene, such as the television playing in the emulator's
            // virtual scene, can change more of a row than a line does. So the grid is shown a few
            // times, and only what it changed every time counts.
            float[] columns = null;
            float[] rows = null;
            int width = 0;
            int height = 0;
            for (int showing = 0; showing < SHOWINGS; showing++) {
                scenario.onActivity(activity -> activity.getCameraView().setGridEnabled(false));
                Thread.sleep(FADE_MILLIS);
                Bitmap without = onScreen(camera);
                scenario.onActivity(activity -> activity.getCameraView().setGridEnabled(true));
                Thread.sleep(FADE_MILLIS);
                Bitmap with = onScreen(camera);
                if (showing == 0) {
                    save(with, "grid");
                }
                width = with.getWidth();
                height = with.getHeight();
                float[][] lines = lines(with, without);
                columns = columns == null ? lines[0] : lowest(columns, lines[0]);
                rows = rows == null ? lines[1] : lowest(rows, lines[1]);
            }
            int[] peakColumns = twoPeaks(columns);
            int[] peakRows = twoPeaks(rows);
            Log.i(TAG, String.format(Locale.US, "%s: columns %s rows %s in %dx%d", backend,
                    Arrays.toString(peakColumns), Arrays.toString(peakRows), width, height));
            assertNear("the first line down", width / 3f, peakColumns[0], width);
            assertNear("the second line down", width * 2f / 3f, peakColumns[1], width);
            assertNear("the first line across", height / 3f, peakRows[0], height);
            assertNear("the second line across", height * 2f / 3f, peakRows[1], height);
        }
    }

    /**
     * Fed readings, the level shows lit while level, in its ordinary colour once tilted, as the
     * ring and dot pointing down, and not at all halfway between; and it reads the real
     * sensor only while it can be seen.
     */
    @Test
    public void theLevelFollowsTheHorizon() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            // The preview alone, to blend the level's colours over: the theme's may be
            // translucent.
            Thread.sleep(SETTLE_MILLIS);
            Bitmap without = onScreen(camera);
            AtomicReference<LevelIndicator> held = new AtomicReference<>();
            scenario.onActivity(activity -> {
                activity.getCameraView().setLevelEnabled(true);
                held.set(child(activity.getCameraView(), LevelIndicator.class));
            });
            LevelIndicator level = held.get();
            Thread.sleep(SETTLE_MILLIS);
            // The activity's own sensor service, which the level registered with: each context
            // has its own, and letting go through another would leave the real sensor feeding it.
            SensorManager sensors = (SensorManager) level.getContext()
                    .getSystemService(Context.SENSOR_SERVICE);
            boolean hasSensor = sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null
                    || sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) != null
                    || sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null;
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                    assertEquals("it reads the sensor while it shows", hasSensor,
                            level.isListening()));

            // From here on the test is the sensor, so the real one is let go of.
            sensors.unregisterListener(level);

            // Level, upright in portrait. Fed repeatedly, so any smoothing has caught up.
            feed(level, 0, 1, 0);
            Bitmap lit = onScreen(camera);
            save(lit, "level-lit");
            int levelColor = level.getLevelColor();
            assertTrue("the level line is not lit at the middle of the preview",
                    nearCentreHas(lit, without, levelColor));
            // Level, the horizon line lies on the fixed marks outside the ring, lit with them.
            float density = level.getResources().getDisplayMetrics().density;
            int mark = Math.round((LevelIndicator.MARK_START_DP + LevelIndicator.HORIZON_DP) / 2
                    * density);
            assertTrue("the line does not lie lit on the marks",
                    near(lit, without, lit.getWidth() / 2 + mark, lit.getHeight() / 2,
                            levelColor));

            // Tilted five degrees clockwise, still pointing level: the line turns and is no
            // longer lit, but the middle of the ladder is, over it, whatever the roll.
            double roll = Math.toRadians(5);
            feed(level, (float) -Math.sin(roll), (float) Math.cos(roll), 0);
            Bitmap tilted = onScreen(camera);
            save(tilted, "level-tilted");
            assertTrue("the middle of the ladder is not lit with the phone tilted",
                    nearCentreHas(tilted, without, levelColor));

            // Tilted, and pointing 4 degrees down: the line is in its ordinary colour, and the
            // dash one above the middle, where the horizon is, in the guide colour.
            double pitch = Math.toRadians(4);
            feed(level, (float) (-Math.sin(roll) * Math.cos(pitch)),
                    (float) (Math.cos(roll) * Math.cos(pitch)), (float) Math.sin(pitch));
            Bitmap guided = onScreen(camera);
            save(guided, "level-guide");
            assertTrue("the tilted line is not drawn in its ordinary colour",
                    nearCentreHas(guided, without, level.getColor()));
            int step = Math.round(LevelIndicator.LADDER_STEP_DP * density);
            assertTrue("the dash nearest the pitch is not lit in the guide colour",
                    near(guided, without, guided.getWidth() / 2, guided.getHeight() / 2 - step,
                            level.getGuideColor()));

            // Pointing down at a table with its top raised 10 degrees: the dot sits 10 degrees
            // towards the bottom of the screen, in the ordinary colour.
            double tilt = Math.toRadians(10);
            feed(level, 0, (float) Math.sin(tilt), (float) Math.cos(tilt));
            Bitmap down = onScreen(camera);
            save(down, "level-top-down");
            int offset = Math.round(10 * LevelIndicator.OFFSET_DP_PER_DEGREE * density);
            assertTrue("the dot is not where straight down is",
                    near(down, without, down.getWidth() / 2, down.getHeight() / 2 + offset,
                            level.getColor()));

            // Flat: the dot fills the target, lit.
            feed(level, 0, 0, 1);
            Bitmap flat = onScreen(camera);
            save(flat, "level-flat");
            assertTrue("the dot is not lit at the middle of the preview",
                    nearCentreHas(flat, without, levelColor));

            // Leant back 30 degrees, as when framing something below: neither shows.
            double lean = Math.toRadians(30);
            feed(level, 0, (float) Math.cos(lean), (float) Math.sin(lean));
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                assertEquals(0f, level.getUprightAlpha(), 0.01f);
                assertEquals(0f, level.getTopDownAlpha(), 0.01f);
            });

            // In the background it stops reading.
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                    assertTrue("it still reads the sensor in the background",
                            !level.isListening()));
        }
    }

    /** Hands the level the same reading several times, then waits for it to be drawn. */
    private static void feed(@NonNull LevelIndicator level, float x, float y, float z)
            throws InterruptedException {
        for (int i = 0; i < 30; i++) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> level.onUp(x, y, z));
        }
        Thread.sleep(FADE_MILLIS);
    }

    /**
     * Whether a colour, near enough, is drawn within a few pixels of the middle of the view, over
     * the frame without it.
     */
    private static boolean nearCentreHas(@NonNull Bitmap frame, @NonNull Bitmap without,
            int color) {
        return near(frame, without, frame.getWidth() / 2, frame.getHeight() / 2, color);
    }

    /**
     * Whether a colour, near enough, is drawn within a few pixels of a point: what it would look
     * like over the frame without it, for a colour that may be translucent.
     */
    private static boolean near(@NonNull Bitmap frame, @NonNull Bitmap without, int centerX,
            int centerY, int color) {
        float alpha = Color.alpha(color) / 255f;
        for (int y = Math.max(0, centerY - 6); y <= Math.min(frame.getHeight() - 1, centerY + 6);
                y++) {
            for (int x = Math.max(0, centerX - 6);
                    x <= Math.min(frame.getWidth() - 1, centerX + 6); x++) {
                int behind = without.getPixel(x, y);
                int expected = Color.rgb(
                        Math.round(Color.red(color) * alpha + Color.red(behind) * (1 - alpha)),
                        Math.round(Color.green(color) * alpha
                                + Color.green(behind) * (1 - alpha)),
                        Math.round(Color.blue(color) * alpha + Color.blue(behind) * (1 - alpha)));
                if (difference(frame.getPixel(x, y), expected) < 40) {
                    return true;
                }
            }
        }
        return false;
    }

    private static float difference(int a, int b) {
        return Math.abs(Color.red(a) - Color.red(b)) + Math.abs(Color.green(a) - Color.green(b))
                + Math.abs(Color.blue(a) - Color.blue(b));
    }

    /**
     * How much the grid changed each column and row of the preview, columns first: for each,
     * the median change along it, less that of the columns or rows 4 to 12 pixels either side. A
     * grid line changes all of its column or row, and is thin; something moving changes only part
     * of one, and a change across the whole preview changes the neighbours alike.
     */
    @NonNull
    private static float[][] lines(@NonNull Bitmap with, @NonNull Bitmap without) {
        int width = with.getWidth();
        int height = with.getHeight();
        int sampledRows = (height + 1) / 2;
        float[][] differences = new float[sampledRows][width];
        for (int y = 0; y < height; y += 2) {
            for (int x = 0; x < width; x++) {
                differences[y / 2][x] = difference(with.getPixel(x, y), without.getPixel(x, y));
            }
        }
        float[] columnMedians = new float[width];
        float[] column = new float[sampledRows];
        for (int x = 0; x < width; x++) {
            for (int row = 0; row < sampledRows; row++) {
                column[row] = differences[row][x];
            }
            columnMedians[x] = median(column);
        }
        float[] rowMedians = new float[sampledRows];
        for (int row = 0; row < sampledRows; row++) {
            rowMedians[row] = median(differences[row]);
        }
        float[] sampledRowLines = aboveNeighbours(rowMedians, 2, 6);
        float[] rows = new float[height];
        for (int row = 0; row < sampledRows; row++) {
            rows[row * 2] = sampledRowLines[row];
        }
        return new float[][] {aboveNeighbours(columnMedians, 4, 12), rows};
    }

    /** The lower of each pair of values. */
    @NonNull
    private static float[] lowest(@NonNull float[] a, @NonNull float[] b) {
        float[] lowest = new float[Math.min(a.length, b.length)];
        for (int i = 0; i < lowest.length; i++) {
            lowest[i] = Math.min(a[i], b[i]);
        }
        return lowest;
    }

    /**
     * Each value less the median of its neighbours from {@code near} to {@code far} places either
     * side, so that what stands out is what is narrower than {@code near}.
     */
    @NonNull
    private static float[] aboveNeighbours(@NonNull float[] values, int near, int far) {
        float[] standing = new float[values.length];
        float[] around = new float[2 * (far - near + 1)];
        for (int i = 0; i < values.length; i++) {
            int count = 0;
            for (int distance = near; distance <= far; distance++) {
                if (i - distance >= 0) {
                    around[count++] = values[i - distance];
                }
                if (i + distance < values.length) {
                    around[count++] = values[i + distance];
                }
            }
            standing[i] = values[i] - median(Arrays.copyOf(around, count));
        }
        return standing;
    }

    /** The middle value, leaving the values as they were. */
    private static float median(@NonNull float[] values) {
        float[] sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    /** The two highest peaks, in order, at least a tenth of the length apart. */
    @NonNull
    private static int[] twoPeaks(@NonNull float[] values) {
        int first = 0;
        for (int i = 1; i < values.length; i++) {
            if (values[i] > values[first]) {
                first = i;
            }
        }
        int second = -1;
        int apart = values.length / 10;
        for (int i = 0; i < values.length; i++) {
            if (Math.abs(i - first) > apart && (second < 0 || values[i] > values[second])) {
                second = i;
            }
        }
        return new int[] {Math.min(first, second), Math.max(first, second)};
    }

    private static void assertNear(@NonNull String what, float expected, int actual, int length) {
        assertTrue(what + " is at " + actual + ", not " + expected,
                Math.abs(expected - actual) <= Math.max(3, length / 100f));
    }

    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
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
        assertTrue("the camera did not open", opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNotNull(held.get());
        return held.get();
    }

    @NonNull
    private static <T extends View> T child(@NonNull CameraView camera, @NonNull Class<T> type) {
        for (int i = 0; i < camera.getChildCount(); i++) {
            if (type.isInstance(camera.getChildAt(i))) {
                return type.cast(camera.getChildAt(i));
            }
        }
        throw new AssertionError("CameraView has no " + type.getSimpleName());
    }

    /** What the view shows, cut out of a screenshot. */
    @NonNull
    private static Bitmap onScreen(@NonNull View view) {
        int[] location = new int[2];
        int[] size = new int[2];
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            view.getLocationOnScreen(location);
            size[0] = view.getWidth();
            size[1] = view.getHeight();
        });
        Bitmap screen = InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .takeScreenshot();
        assertNotNull("the screen could not be captured", screen);
        int left = Math.max(location[0], 0);
        int top = Math.max(location[1], 0);
        return Bitmap.createBitmap(screen, left, top, Math.min(size[0], screen.getWidth() - left),
                Math.min(size[1], screen.getHeight() - top));
    }

    /** Keeps a frame in the app's external files, under frames, to look at after the run. */
    private void save(@NonNull Bitmap frame, @NonNull String name) {
        File directory = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null), "frames");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            return;
        }
        File file = new File(directory,
                (backend + "-" + name).toLowerCase(Locale.US) + ".png");
        try (FileOutputStream out = new FileOutputStream(file)) {
            frame.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException e) {
            Log.w(TAG, "Unable to keep " + name, e);
        }
    }
}
