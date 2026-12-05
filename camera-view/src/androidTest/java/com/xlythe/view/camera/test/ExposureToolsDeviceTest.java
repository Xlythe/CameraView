package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Window;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.Histogram;
import com.xlythe.view.camera.Waveform;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.GlFrame;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The exposure tools on a real preview: a chart of grey steps drawn through a frame renderer,
 * so the histogram, the waveform, the zebras and the false colour each have a known answer, and
 * the picture and the recording taken with every tool on can be checked for marks.
 *
 * <p>The chart is black on the left 30%, white on the right 30%, and sixteen steps from black to
 * white across the middle 40%, drawn in the coordinates of the picture as it is shown, so it
 * reads left to right on the screen whatever the camera's orientation. The steps are inside any
 * centred crop the preview makes, with some black and white either side.</p>
 */
@RunWith(Parameterized.class)
public final class ExposureToolsDeviceTest {
    /** Both backends that put frames through GL, which the chart is drawn with. */
    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X);
    }

    @Parameterized.Parameter
    public CameraView.Backend backend;

    /** Where the numbers go: {@code adb logcat -s ExposureTools}. */
    private static final String TAG = "ExposureTools";

    private static final long TIMEOUT_SECONDS = 30;

    /** How long the listeners are heard, to count their rate. */
    private static final long LISTEN_MILLIS = 3_000;

    /** How many steps the chart's middle half has, black to white. */
    private static final int STEPS = 16;

    /** How far a channel of a captured grey may stray from the others, after compression. */
    private static final int GREY_TOLERANCE = 16;

    /** The level zebras start at by default: 95% of white. */
    private static final int ZEBRA_LEVEL = 242;

    /**
     * How far from a step's edge a column is checked from, in pixels: the marks are worked out
     * at about a quarter of the screen's size and scaled up smoothly, so they blur this far.
     */
    private static final int SETTLE_PIXELS = 8;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useTheBackendUnderTest() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** Draws the chart, and nothing of the camera. */
    private static final class Steps implements FrameRenderer {
        /** How many frames it drew, for the camera's frame rate. */
        final AtomicInteger frames = new AtomicInteger();

        @Override
        public boolean onDrawFrame(@NonNull GlFrame frame) {
            int width = frame.getWidth();
            int height = frame.getHeight();
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
            int side = width * 3 / 10;
            clear(0, side, height, 0f);
            clear(width - side, width, height, 1f);
            int left = side;
            int span = width - 2 * side;
            for (int step = 0; step < STEPS; step++) {
                clear(left + span * step / STEPS, left + span * (step + 1) / STEPS, height,
                        level(step) / 255f);
            }
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
            frames.incrementAndGet();
            return true;
        }

        private static void clear(int from, int to, int height, float grey) {
            GLES20.glScissor(from, 0, to - from, height);
            GLES20.glClearColor(grey, grey, grey, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        }
    }

    /** The grey of a step of the chart's middle, 0 to 255. */
    private static int level(int step) {
        return step * 255 / (STEPS - 1);
    }

    /**
     * The histogram finds the chart's levels, the waveform finds them rising left to right, and
     * both arrive at ten a second at most; after the camera closes and opens again, they come
     * back.
     */
    @Test
    public void theScopesReadTheChart() throws Exception {
        withOpenCamera(new Steps(), (scenario, camera, steps) -> {
            List<Histogram> histograms = new ArrayList<>();
            List<Waveform> waveforms = new ArrayList<>();
            List<Long> heardAt = new ArrayList<>();
            onMain(() -> {
                camera.setOnHistogramListener(histogram -> {
                    histograms.add(histogram);
                    heardAt.add(SystemClock.uptimeMillis());
                });
                camera.setOnWaveformListener(waveforms::add);
            });
            Thread.sleep(LISTEN_MILLIS);
            onMain(() -> {
                camera.setOnHistogramListener(null);
                camera.setOnWaveformListener(null);
            });
            Thread.sleep(300);
            int heard = onMain(histograms::size);
            Log.i(TAG, backend + " histograms in " + LISTEN_MILLIS + " ms: " + heard
                    + ", waveforms: " + waveforms.size());
            assertTrue("histograms arrived: " + heard, heard >= 5);
            assertTrue("at most ten a second: " + heard, heard <= LISTEN_MILLIS / 100 + 1);
            for (int i = 1; i < heardAt.size(); i++) {
                assertTrue("a report less than 100 ms after the last",
                        heardAt.get(i) - heardAt.get(i - 1) >= 99);
            }

            Histogram histogram = histograms.get(histograms.size() - 1);
            int total = histogram.getPixelCount();
            StringBuilder steps16 = new StringBuilder();
            int[] stepCounts = new int[STEPS];
            for (int step = 0; step < STEPS; step++) {
                stepCounts[step] = near(histogram, level(step), 2);
                steps16.append(String.format(Locale.US, " %d:%.3f", level(step),
                        stepCounts[step] / (float) total));
            }
            Log.i(TAG, backend + " histogram of " + total + " pixels, share at each step:"
                    + steps16);
            // Black and white each show either side of the steps, however the preview crops.
            assertTrue("black is a large share", stepCounts[0] > total / 20);
            assertTrue("white is a large share", stepCounts[STEPS - 1] > total / 20);
            int counted = 0;
            for (int count : stepCounts) {
                counted += count;
            }
            assertTrue("nearly every pixel is at one of the steps: " + counted + " of " + total,
                    counted > total * 0.9);
            for (int step = 1; step < STEPS - 1; step++) {
                assertTrue("step " + level(step) + " is there", stepCounts[step] > 0);
                assertEquals("red counts the grey as luma does", histogram.getLuma(level(step)),
                        histogram.getRed(level(step)), histogram.getLuma(level(step)) / 10f + 2);
            }

            Waveform waveform = waveforms.get(waveforms.size() - 1);
            float previous = -1;
            StringBuilder means = new StringBuilder();
            for (int column = 0; column < waveform.getColumnCount(); column++) {
                float mean = meanLevel(waveform, column);
                if (column % Math.max(1, waveform.getColumnCount() / 16) == 0) {
                    means.append(String.format(Locale.US, " %.0f", mean));
                }
                assertTrue("column " + column + " rises: " + mean + " after " + previous,
                        mean >= previous - 3);
                previous = Math.max(previous, mean);
            }
            Log.i(TAG, backend + " waveform " + waveform.getColumnCount() + " columns x "
                    + waveform.getRowCount() + " rows, mean level left to right:" + means);
            assertTrue("the left edge is black", meanLevel(waveform, 0) < 8);
            assertTrue("the right edge is white",
                    meanLevel(waveform, waveform.getColumnCount() - 1) > 247);

            // Closed and opened again, the listener hears the new preview.
            List<Histogram> again = new ArrayList<>();
            CountDownLatch reopened = new CountDownLatch(1);
            onMain(() -> {
                camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
                    @Override public void onCameraOpened() {
                        reopened.countDown();
                    }

                    @Override public void onCameraClosed() {}
                });
                camera.close();
                camera.setOnHistogramListener(again::add);
                camera.open();
            });
            assertTrue("the camera opened again", reopened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            Thread.sleep(2_000);
            int afterReopen = onMain(again::size);
            Log.i(TAG, backend + " histograms in 2 s after reopening: " + afterReopen);
            assertTrue("histograms after reopening", afterReopen > 0);
            onMain(() -> camera.setOnHistogramListener(null));
        });
    }

    /**
     * Zebras stripe only the white; false colour paints each of the scale's bands in its colour
     * over a grey preview; and with every tool on, the picture and the recording carry none of
     * it. The preview keeps its frame rate with every tool on.
     *
     * <p>Each column of the screen is checked against the grey it shows without the tools, so
     * the checks hold however the preview crops the chart.</p>
     */
    @Test
    public void theOverlaysMarkThePreviewAndNotTheFiles() throws Exception {
        withOpenCamera(new Steps(), (scenario, camera, steps) -> {
            float plainRate = frameRate(scenario);
            int plainFrames = steps.frames.get();
            Bitmap plain = ShownFrames.onScreen(camera);
            ShownFrames.save(plain, backend + "-plain");
            int width = plain.getWidth();
            int row = plain.getHeight() / 2;
            int[] grey = new int[width];
            for (int x = 0; x < width; x++) {
                grey[x] = Color.green(plain.getPixel(x, row));
            }

            onMain(() -> camera.setZebraEnabled(true));
            Thread.sleep(1_000);
            Bitmap zebras = ShownFrames.onScreen(camera);
            ShownFrames.save(zebras, backend + "-zebras");
            int striped = 0;
            int strayStripes = 0;
            int whiteColumns = 0;
            for (int x = 0; x < width; x++) {
                if (!isSettled(grey, x)) {
                    continue;
                }
                boolean white = grey[x] >= ZEBRA_LEVEL;
                if (white) {
                    whiteColumns++;
                }
                for (int y = row - 40; y < row + 40; y += 2) {
                    if (isColoured(zebras.getPixel(x, y))) {
                        if (white) {
                            striped++;
                        } else {
                            strayStripes++;
                        }
                    }
                }
            }
            Log.i(TAG, backend + " zebras: " + striped + " striped pixels over " + whiteColumns
                    + " white columns, " + strayStripes + " elsewhere");
            assertTrue("zebras stripe the white", striped > whiteColumns * 5);
            assertEquals("zebras stay off the rest", 0, strayStripes);

            onMain(() -> {
                camera.setZebraEnabled(false);
                camera.setFalseColorEnabled(true);
            });
            Thread.sleep(1_000);
            float toolsRate = frameRate(scenario);
            Bitmap falseColor = ShownFrames.onScreen(camera);
            ShownFrames.save(falseColor, backend + "-false-colour");
            int checked = 0;
            int wrong = 0;
            StringBuilder bands = new StringBuilder();
            int lastBand = -1;
            for (int x = 0; x < width; x++) {
                if (!isSettled(grey, x)) {
                    continue;
                }
                checked++;
                int expected = falseColorOf(grey[x]);
                int shown = falseColor.getPixel(x, row);
                boolean right = expected == 0 ? chroma(shown) < GREY_TOLERANCE
                        : near(shown, expected, 48);
                if (!right) {
                    wrong++;
                }
                if (expected != lastBand) {
                    bands.append(String.format(Locale.US, " x%d:%d->%08x", x, grey[x], shown));
                    lastBand = expected;
                }
            }
            Log.i(TAG, backend + " false colour: " + wrong + " of " + checked
                    + " columns off the scale;" + bands);
            assertTrue("false colour follows the scale: " + wrong + " of " + checked,
                    wrong <= checked / 50);

            // Every tool on, then a picture and a recording.
            onMain(() -> {
                camera.setZebraEnabled(true);
                camera.setOnHistogramListener(histogram -> { });
                camera.setOnWaveformListener(waveform -> { });
            });
            File picture = temporaryFile(".jpg");
            File video = temporaryFile(".mp4");
            CountDownLatch pictured = new CountDownLatch(1);
            CountDownLatch recorded = new CountDownLatch(1);
            AtomicReference<File> pictureFile = new AtomicReference<>();
            AtomicReference<File> videoFile = new AtomicReference<>();
            onMain(() -> {
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File file) {
                        pictureFile.set(file);
                        pictured.countDown();
                    }

                    @Override public void onFailure() {
                        pictured.countDown();
                    }
                });
                camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File file) {
                        videoFile.set(file);
                        recorded.countDown();
                    }

                    @Override public void onFailure() {
                        recorded.countDown();
                    }
                });
                camera.takePicture(picture);
            });
            assertTrue("the picture reported", pictured.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            onMain(() -> camera.startRecording(video));
            Thread.sleep(2_500);
            onMain(camera::stopRecording);
            assertTrue("the recording reported", recorded.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertNotNull("a picture was written", pictureFile.get());
            assertUnmarked("picture", ShownFrames.ofPicture(pictureFile.get()));
            Assume.assumeTrue("this device's encoder produced no video",
                    videoFile.get() != null && videoFile.get().length() > 0);
            Bitmap frame = ShownFrames.ofRecording(videoFile.get(), 1_000_000);
            Assume.assumeTrue("no frame could be decoded from the recording", frame != null);
            assertUnmarked("recording", frame);

            int cameraFrames = steps.frames.get() - plainFrames;
            Log.i(TAG, backend + String.format(Locale.US,
                    " window frames a second: %.1f without the tools, %.1f with them;"
                            + " the camera drew %d frames meanwhile", plainRate, toolsRate,
                    cameraFrames));
            if (plainRate > 0) {
                assertTrue("the preview keeps its frame rate: " + toolsRate + " against "
                        + plainRate, toolsRate >= plainRate * 0.85f);
            }
            onMain(() -> {
                camera.setOnHistogramListener(null);
                camera.setOnWaveformListener(null);
                camera.setZebraEnabled(false);
                camera.setFalseColorEnabled(false);
            });
        });
    }

    /**
     * Whether a column shows the same grey as those within {@link #SETTLE_PIXELS} of it: far
     * enough from a step's edge that marks scaled up from the sample have settled too.
     */
    private static boolean isSettled(@NonNull int[] grey, int x) {
        for (int i = Math.max(0, x - SETTLE_PIXELS);
                i <= Math.min(grey.length - 1, x + SETTLE_PIXELS); i++) {
            if (Math.abs(grey[i] - grey[x]) > 1) {
                return false;
            }
        }
        return true;
    }

    /** Whether two colours are within {@code tolerance} in every channel. */
    private static boolean near(int a, int b, int tolerance) {
        return Math.abs(Color.red(a) - Color.red(b)) <= tolerance
                && Math.abs(Color.green(a) - Color.green(b)) <= tolerance
                && Math.abs(Color.blue(a) - Color.blue(b)) <= tolerance;
    }

    /**
     * The false-colour scale CameraView documents, by 8-bit level: purple to 2.5%, blue to 4%,
     * green 38% to 42%, pink 52% to 56%, yellow 97% to 99%, red above; 0 between the bands.
     */
    private static int falseColorOf(int level) {
        if (level <= 6) return 0xFF8000FF;
        if (level <= 10) return 0xFF0060FF;
        if (level >= 97 && level <= 107) return 0xFF00D000;
        if (level >= 133 && level <= 142) return 0xFFFF80C0;
        if (level >= 248 && level <= 252) return 0xFFFFFF00;
        if (level >= 253) return 0xFFFF0000;
        return 0;
    }

    /** Asserts a captured chart is all grey: no stripe and no false colour reached it. */
    private void assertUnmarked(@NonNull String what, @NonNull Bitmap frame) {
        ShownFrames.save(frame, backend + "-" + what);
        int coloured = 0;
        int sampled = 0;
        for (int y = 0; y < frame.getHeight(); y += 4) {
            for (int x = 0; x < frame.getWidth(); x += 4) {
                sampled++;
                if (chroma(frame.getPixel(x, y)) > GREY_TOLERANCE) {
                    coloured++;
                }
            }
        }
        Log.i(TAG, backend + " " + what + ": " + coloured + " of " + sampled
                + " sampled pixels carry colour");
        assertTrue(what + " carries no marks: " + coloured + " of " + sampled,
                coloured < sampled / 100);
    }

    /** How far apart a pixel's channels are: 0 for grey. */
    private static int chroma(int pixel) {
        int r = Color.red(pixel);
        int g = Color.green(pixel);
        int b = Color.blue(pixel);
        return Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));
    }

    /** Whether a pixel of the chart has been coloured by a mark. */
    private static boolean isColoured(int pixel) {
        return chroma(pixel) > 40;
    }

    /** Pixels within {@code spread} levels of a luma level. */
    private static int near(@NonNull Histogram histogram, int level, int spread) {
        int count = 0;
        for (int l = Math.max(0, level - spread); l <= Math.min(255, level + spread); l++) {
            count += histogram.getLuma(l);
        }
        return count;
    }

    /** A waveform column's mean level. */
    private static float meanLevel(@NonNull Waveform waveform, int column) {
        long sum = 0;
        long count = 0;
        for (int level = 0; level < Waveform.LEVELS; level++) {
            int n = waveform.getCount(column, level);
            sum += (long) n * level;
            count += n;
        }
        return count == 0 ? -1 : (float) sum / count;
    }

    /**
     * How many frames a second the window draws over a second, which a preview's every new
     * frame makes it do; 0 below API 24, which cannot say.
     */
    private static float frameRate(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        if (Build.VERSION.SDK_INT < 24) {
            return 0;
        }
        AtomicInteger frames = new AtomicInteger();
        Window.OnFrameMetricsAvailableListener listener =
                (window, metrics, dropped) -> frames.addAndGet(1 + dropped);
        Handler handler = new Handler(Looper.getMainLooper());
        scenario.onActivity(activity ->
                activity.getWindow().addOnFrameMetricsAvailableListener(listener, handler));
        Thread.sleep(2_000);
        scenario.onActivity(activity ->
                activity.getWindow().removeOnFrameMetricsAvailableListener(listener));
        return frames.get() / 2f;
    }

    private interface CameraAction {
        void run(@NonNull ActivityScenario<CameraTestActivity> scenario,
                @NonNull CameraView camera, @NonNull Steps steps) throws Exception;
    }

    /** Opens the camera drawing the chart, and runs the action. */
    private void withOpenCamera(@NonNull Steps steps, @NonNull CameraAction action)
            throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            AtomicReference<Boolean> effects = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                effects.set(camera.isFrameEffectSupported());
                camera.setFrameRenderer(steps);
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
            Assume.assumeTrue("this build reports no frame effects",
                    Boolean.TRUE.equals(effects.get()));
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            onMain(() -> {
                DeviceState.turnTheFlashOff(camera);
                camera.setShutterSoundEnabled(false);
            });
            // The first frames the renderer draws take a moment to reach the screen.
            Thread.sleep(1_500);
            try {
                action.run(scenario, camera, steps);
            } finally {
                scenario.onActivity(activity -> {
                    activity.getCameraView().setFrameRenderer(null);
                    activity.getCameraView().close();
                });
            }
        }
    }

    @NonNull
    private static File temporaryFile(@NonNull String extension) throws Exception {
        File file = File.createTempFile("exposure", extension,
                ApplicationProvider.getApplicationContext().getCacheDir());
        assertTrue(file.delete() || !file.exists());
        return file;
    }
}
