package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;

import com.xlythe.view.camera.shadow.ShadowRampTextureView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowSystemClock;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * The exposure tools: the histogram and waveform counted from what the preview shows, and the
 * zebra and false-colour marks drawn over it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowRampTextureView.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ExposureToolsTest {
    /** How long a sample may take on the worker before the test gives up on it. */
    private static final long WORK_TIMEOUT_MILLIS = 5_000;

    /** The preview's width in the tests, small enough to be sampled whole. */
    private static final int WIDTH = 320;

    /** The preview's height in the tests. */
    private static final int HEIGHT = 240;

    private Activity activity;

    @Before
    public void setUp() {
        ShadowRampTextureView.reset();
        activity = Robolectric.buildActivity(Activity.class).setup().get();
    }

    // ---------- The numbers ----------

    /** Grey is its own luma, and each primary is its Rec. 709 share of white. */
    @Test
    public void lumaIsRec709() {
        assertEquals(0, ExposureTools.luma(Color.BLACK));
        assertEquals(255, ExposureTools.luma(Color.WHITE));
        for (int level = 0; level < 256; level++) {
            assertEquals(level, ExposureTools.luma(Color.rgb(level, level, level)));
        }
        assertEquals(53, ExposureTools.luma(Color.RED));
        assertEquals(182, ExposureTools.luma(Color.GREEN));
        assertEquals(18, ExposureTools.luma(Color.BLUE));
    }

    /** A ramp of every level, four rows deep, puts four pixels at each level of every channel. */
    @Test
    public void aRampFillsEveryLevelEvenly() {
        int[] pixels = ramp(256, 4);

        Histogram histogram = ExposureTools.histogram(pixels, pixels.length);

        assertEquals(1024, histogram.getPixelCount());
        for (int level = 0; level < Histogram.LEVELS; level++) {
            assertEquals(4, histogram.getLuma(level));
            assertEquals(4, histogram.getRed(level));
            assertEquals(4, histogram.getGreen(level));
            assertEquals(4, histogram.getBlue(level));
        }
    }

    /** Each channel is counted on its own, and luma by its weighting of the three. */
    @Test
    public void eachChannelIsCountedOnItsOwn() {
        int[] pixels = {Color.RED, Color.RED, Color.GREEN, Color.rgb(10, 20, 30)};

        Histogram histogram = ExposureTools.histogram(pixels, pixels.length);

        assertEquals(2, histogram.getRed(255));
        assertEquals(1, histogram.getRed(0));
        assertEquals(1, histogram.getRed(10));
        assertEquals(1, histogram.getGreen(255));
        assertEquals(2, histogram.getGreen(0));
        assertEquals(1, histogram.getBlue(30));
        assertEquals(3, histogram.getBlue(0));
        assertEquals(2, histogram.getLuma(53));
        assertEquals(1, histogram.getLuma(182));
        assertEquals(1, histogram.getLuma(ExposureTools.luma(Color.rgb(10, 20, 30))));
    }

    /** Pixels outside the preview, left transparent, are not counted. */
    @Test
    public void pixelsOutsideThePreviewAreNotCounted() {
        int[] pixels = {Color.WHITE, 0, 0x40FFFFFF, Color.BLACK};

        Histogram histogram = ExposureTools.histogram(pixels, pixels.length);
        Waveform waveform = ExposureTools.waveform(pixels, 4, 1);

        assertEquals(2, histogram.getPixelCount());
        assertEquals(1, histogram.getLuma(255));
        assertEquals(1, histogram.getLuma(0));
        assertEquals(0, waveform.getCount(1, 0));
        assertEquals(0, waveform.getCount(2, 255));
    }

    /** A ramp across the columns is a diagonal trace: each column all at its own level. */
    @Test
    public void aRampIsADiagonalWaveform() {
        Waveform waveform = ExposureTools.waveform(ramp(256, 3), 256, 3);

        assertEquals(256, waveform.getColumnCount());
        assertEquals(3, waveform.getRowCount());
        for (int column = 0; column < 256; column++) {
            for (int level = 0; level < Waveform.LEVELS; level++) {
                assertEquals(level == column ? 3 : 0, waveform.getCount(column, level));
            }
        }
    }

    /** A column past the waveform's edge is an error, not another column's counts. */
    @Test(expected = IndexOutOfBoundsException.class)
    public void aColumnPastTheEdgeThrows() {
        ExposureTools.waveform(ramp(4, 1), 4, 1).getCount(4, 0);
    }

    /** Zebras start at the threshold as a level, and take everything brighter. */
    @Test
    public void zebrasMarkFromTheThresholdUp() {
        assertEquals(242, ExposureTools.zebraLevel(0.95f));
        assertEquals(179, ExposureTools.zebraLevel(0.7f));
        assertEquals(255, ExposureTools.zebraLevel(1.5f));
        assertEquals(0, ExposureTools.zebraLevel(-1f));
        int[] pixels = ramp(256, 1);
        int[] marks = new int[256];

        ExposureTools.zebra(pixels, marks, 256, 242);

        for (int level = 0; level < 256; level++) {
            assertEquals("level " + level, level >= 242 ? 0xFF000000 : 0, marks[level]);
        }
    }

    /** The false-colour scale's bands, and nothing between them. */
    @Test
    public void falseColourFollowsTheScale() {
        int[] expected = new int[256];
        for (int level = 0; level <= 6; level++) {
            expected[level] = ExposureTools.FALSE_COLOR_CRUSHED;
        }
        for (int level = 7; level <= 10; level++) {
            expected[level] = ExposureTools.FALSE_COLOR_SHADOW;
        }
        for (int level = 97; level <= 107; level++) {
            expected[level] = ExposureTools.FALSE_COLOR_GREY;
        }
        for (int level = 133; level <= 142; level++) {
            expected[level] = ExposureTools.FALSE_COLOR_SKIN;
        }
        for (int level = 248; level <= 252; level++) {
            expected[level] = ExposureTools.FALSE_COLOR_BRIGHT;
        }
        for (int level = 253; level <= 255; level++) {
            expected[level] = ExposureTools.FALSE_COLOR_CLIPPED;
        }
        int[] marks = new int[256];

        ExposureTools.falseColor(ramp(256, 1), marks, 256);

        assertArrayEquals(expected, marks);
    }

    /** A large view is sampled at about the sample's size, and a small one whole. */
    @Test
    public void largeViewsAreSampledSmaller() {
        assertEquals(1f, ExposureTools.sampleScale(WIDTH, HEIGHT), 0f);
        float scale = ExposureTools.sampleScale(1080, 2340);
        long pixels = Math.round(1080 * scale) * Math.round(2340 * scale);
        assertTrue("about " + ExposureTools.SAMPLE_PIXELS + " pixels, not " + pixels,
                Math.abs(pixels - ExposureTools.SAMPLE_PIXELS) < ExposureTools.SAMPLE_PIXELS / 50);
    }

    // ---------- The sampler ----------

    /**
     * The histogram of a ramp on the preview comes back flat, every level counted, and the same
     * in every channel, since the ramp is grey.
     */
    @Test
    public void theHistogramOfARampIsFlat() {
        ExposureTools tools = attach(null);
        List<Histogram> heard = new ArrayList<>();
        tools.setOnHistogramListener(heard::add);

        tools.onPreviewFrame();
        await(() -> !heard.isEmpty());

        Histogram histogram = heard.get(0);
        assertEquals(WIDTH * HEIGHT, histogram.getPixelCount());
        for (int level = 0; level < Histogram.LEVELS; level++) {
            // 320 columns over 256 levels: each level has one column or two.
            int count = histogram.getLuma(level);
            assertTrue("level " + level + " has " + count,
                    count == HEIGHT || count == 2 * HEIGHT);
            assertEquals(count, histogram.getRed(level));
            assertEquals(count, histogram.getGreen(level));
            assertEquals(count, histogram.getBlue(level));
        }
    }

    /** The waveform of a ramp across the preview rises with the columns, left to right. */
    @Test
    public void theWaveformOfARampRisesAcrossTheView() {
        ExposureTools tools = attach(null);
        List<Waveform> heard = new ArrayList<>();
        tools.setOnWaveformListener(heard::add);

        tools.onPreviewFrame();
        await(() -> !heard.isEmpty());

        Waveform waveform = heard.get(0);
        assertEquals(WIDTH, waveform.getColumnCount());
        assertEquals(HEIGHT, waveform.getRowCount());
        for (int column = 0; column < WIDTH; column++) {
            int level = Math.round(column * 255f / (WIDTH - 1));
            assertEquals("column " + column, HEIGHT, waveform.getCount(column, level));
        }
    }

    /**
     * The sample is turned the way the view shows the preview: turned a quarter, the ramp runs
     * down the view, so every column holds all of it rather than one level.
     */
    @Test
    public void theWaveformFollowsTheViewsTransform() {
        Matrix quarterTurn = new Matrix();
        quarterTurn.setRotate(90, HEIGHT / 2f, HEIGHT / 2f);
        ExposureTools tools = attach(quarterTurn, HEIGHT, HEIGHT);
        List<Waveform> heard = new ArrayList<>();
        tools.setOnWaveformListener(heard::add);

        tools.onPreviewFrame();
        await(() -> !heard.isEmpty());

        Waveform waveform = heard.get(0);
        for (int column = 0; column < waveform.getColumnCount(); column++) {
            int dark = 0;
            int bright = 0;
            for (int level = 0; level < 8; level++) {
                dark += waveform.getCount(column, level);
                bright += waveform.getCount(column, 255 - level);
            }
            assertTrue("column " + column + " has the dark end", dark > 0);
            assertTrue("column " + column + " has the bright end", bright > 0);
        }
    }

    /** However often the preview draws, the listeners hear at most ten times a second. */
    @Test
    public void theListenersHearTenTimesASecondAtMost() {
        ExposureTools tools = attach(null);
        List<Long> heardAt = new ArrayList<>();
        tools.setOnHistogramListener(histogram -> heardAt.add(SystemClock.uptimeMillis()));
        tools.setOnWaveformListener(waveform -> { });

        // A hundred frames a second, for a second.
        for (int frame = 0; frame < 100; frame++) {
            tools.onPreviewFrame();
            await(() -> !tools.isBusy());
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS);
        }

        assertEquals(10, heardAt.size());
        for (int i = 1; i < heardAt.size(); i++) {
            assertTrue(heardAt.get(i) - heardAt.get(i - 1)
                    >= ExposureTools.REPORT_INTERVAL_MILLIS);
        }
        assertEquals("sampled only for the reports", 10, ShadowRampTextureView.samples());
    }

    /**
     * A main thread that falls behind still hears at most ten reports a second. Here a frame
     * runs late, ahead of a report already waiting, so the next sample comes back while that
     * report still waits; the main thread then falls behind past when both were due.
     */
    @Test
    public void theListenersHearTenTimesASecondAtMostWhenTheMainThreadFallsBehind()
            throws Exception {
        ExposureTools tools = attach(null);
        List<Long> heardAt = new ArrayList<>();
        tools.setOnHistogramListener(histogram -> heardAt.add(SystemClock.uptimeMillis()));
        long start = SystemClock.uptimeMillis();

        // A first sample that takes 50 ms to work out, heard at once.
        tools.onPreviewFrame();
        awaitWorker(tools);
        ShadowSystemClock.advanceBy(Duration.ofMillis(50));
        ShadowLooper.idleMainLooper();
        // The next, 100 ms after the first was taken, waits until 100 ms after the first report.
        ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS);
        tools.onPreviewFrame();
        awaitWorker(tools);
        ShadowLooper.idleMainLooper();
        // A frame due before that report runs 60 ms after it, and takes 30 ms.
        ShadowSystemClock.advanceBy(Duration.ofMillis(110));
        tools.onPreviewFrame();
        awaitWorker(tools);
        ShadowSystemClock.advanceBy(Duration.ofMillis(30));
        ShadowLooper.idleMainLooper();
        // The next frame's sample comes back while the last still waits for its turn.
        ShadowLooper.idleMainLooper(70, TimeUnit.MILLISECONDS);
        tools.onPreviewFrame();
        awaitWorker(tools);
        ShadowLooper.idleMainLooper();
        // Then the main thread falls behind, past when that one was due.
        ShadowSystemClock.advanceBy(Duration.ofMillis(120));
        ShadowLooper.idleMainLooper();
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS);

        assertTrue("heard " + heardAt.size(), heardAt.size() >= 3);
        for (int i = 1; i < heardAt.size(); i++) {
            assertTrue("reports at " + (heardAt.get(i - 1) - start) + " and "
                            + (heardAt.get(i) - start) + " ms",
                    heardAt.get(i) - heardAt.get(i - 1) >= ExposureTools.REPORT_INTERVAL_MILLIS);
        }
    }

    /** With an overlay showing, the preview is sampled twenty times a second, for its marks. */
    @Test
    public void overlaysAreSampledTwentyTimesASecond() {
        ExposureTools tools = attach(null);
        tools.setZebraEnabled(true);

        for (int frame = 0; frame < 100; frame++) {
            tools.onPreviewFrame();
            await(() -> !tools.isBusy());
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS);
        }

        // Twenty, give or take the frame either end of the second.
        long expected = 1000 / ExposureTools.OVERLAY_INTERVAL_MILLIS;
        int samples = ShadowRampTextureView.samples();
        assertTrue(samples + " samples", Math.abs(samples - expected) <= 1);
    }

    /** Zebras mark exactly the part of the ramp at or above the threshold. */
    @Test
    public void zebrasMarkTheBrightEndOfTheRamp() {
        ExposureTools tools = attach(null);
        tools.setZebraEnabled(true);
        assertEquals(View.VISIBLE, tools.getVisibility());

        tools.onPreviewFrame();
        await(() -> tools.getZebraMask() != null);

        Bitmap mask = tools.getZebraMask();
        for (int x = 0; x < mask.getWidth(); x++) {
            int level = Math.round(x * 255f / (WIDTH - 1));
            boolean marked = Color.alpha(mask.getPixel(x, HEIGHT / 2)) == 0xFF;
            assertEquals("column " + x + " at level " + level, level >= 242, marked);
        }
    }

    /** A lower threshold marks more of the ramp. */
    @Test
    public void aLowerThresholdMarksMore() {
        ExposureTools tools = attach(null);
        tools.setZebraThreshold(0.7f);
        tools.setZebraEnabled(true);

        tools.onPreviewFrame();
        await(() -> tools.getZebraMask() != null);

        Bitmap mask = tools.getZebraMask();
        int first = -1;
        for (int x = 0; x < mask.getWidth() && first < 0; x++) {
            if (Color.alpha(mask.getPixel(x, 0)) == 0xFF) {
                first = x;
            }
        }
        assertEquals(Math.round(179 * (WIDTH - 1) / 255f), first, 1);
    }

    /** False colour paints the ramp's bands, and leaves the levels between them clear. */
    @Test
    public void falseColourPaintsTheRampsBands() {
        ExposureTools tools = attach(null);
        tools.setFalseColorEnabled(true);

        tools.onPreviewFrame();
        await(() -> tools.getFalseColorMarks() != null);

        Bitmap marks = tools.getFalseColorMarks();
        for (int x = 0; x < marks.getWidth(); x++) {
            int level = Math.round(x * 255f / (WIDTH - 1));
            assertEquals("column " + x + " at level " + level,
                    ExposureTools.falseColorOf(level), marks.getPixel(x, 0));
        }
    }

    /** Marks of a preview that has stopped are taken off, even one still being worked out. */
    @Test
    public void clearingDropsTheMarksAndTheSampleInFlight() {
        ExposureTools tools = attach(null);
        tools.setZebraEnabled(true);
        tools.onPreviewFrame();
        await(() -> tools.getZebraMask() != null);
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);

        tools.onPreviewFrame();
        tools.clear();
        await(() -> !tools.isBusy());

        assertNull(tools.getZebraMask());
    }

    /** Nothing is sampled with every tool off, or while the preview is hidden. */
    @Test
    public void nothingIsSampledWhenUnwantedOrHidden() {
        ExposureTools tools = attach(null);
        tools.onPreviewFrame();
        assertFalse(tools.isSampling());
        assertEquals(0, ShadowRampTextureView.samples());

        tools.setZebraEnabled(true);
        ((View) tools.getParent()).setVisibility(View.GONE);
        tools.onPreviewFrame();
        assertEquals(0, ShadowRampTextureView.samples());

        ((View) tools.getParent()).setVisibility(View.VISIBLE);
        tools.onPreviewFrame();
        assertEquals(1, ShadowRampTextureView.samples());
    }

    /** Turning the last overlay off fades the marks out and takes them away. */
    @Test
    public void theMarksFadeOutWithTheLastOverlay() {
        ExposureTools tools = attach(null);
        tools.setZebraEnabled(true);
        tools.setFalseColorEnabled(true);
        tools.onPreviewFrame();
        await(() -> tools.getZebraMask() != null && tools.getFalseColorMarks() != null);

        tools.setZebraEnabled(false);
        assertNull(tools.getZebraMask());
        assertNotNull(tools.getFalseColorMarks());
        assertEquals(View.VISIBLE, tools.getVisibility());
        tools.setFalseColorEnabled(false);
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS);

        assertNull(tools.getFalseColorMarks());
        assertEquals(View.INVISIBLE, tools.getVisibility());
    }

    // ---------- On CameraView ----------

    /** Off by default; turned on, both survive a configuration change. */
    @Test
    public void theOverlaysAreOffUntilAskedForAndSurviveARestore() {
        CameraView camera = new CameraView(activity);
        camera.setId(1);
        ExposureTools tools = child(camera);
        assertFalse(camera.isZebraEnabled());
        assertFalse(camera.isFalseColorEnabled());
        assertEquals(View.INVISIBLE, tools.getVisibility());

        camera.setZebraEnabled(true);
        camera.setFalseColorEnabled(true);
        assertTrue(tools.isZebraEnabled());
        assertTrue(tools.isFalseColorEnabled());
        assertEquals(View.VISIBLE, tools.getVisibility());

        android.util.SparseArray<android.os.Parcelable> state = new android.util.SparseArray<>();
        camera.saveHierarchyState(state);
        CameraView restored = new CameraView(activity);
        restored.setId(1);
        restored.restoreHierarchyState(state);
        assertTrue(restored.isZebraEnabled());
        assertTrue(restored.isFalseColorEnabled());
        assertTrue(child(restored).isZebraEnabled());
    }

    /**
     * The layout's threshold and colour reach the zebras, and Compose's settings win over them
     * until cleared.
     */
    @Test
    public void theLayoutStylesTheZebrasAndTheSettingsWin() {
        AttributeSet attrs = Robolectric.buildAttributeSet()
                .addAttribute(R.attr.zebraThreshold, "70%")
                .addAttribute(R.attr.zebraColor, "#FF00FF00")
                .build();
        CameraView camera = new CameraView(activity, attrs);
        ExposureTools tools = child(camera);
        assertEquals(0.7f, tools.getZebraThreshold(), 1e-6f);
        assertEquals(0xFF00FF00, tools.getZebraColor());

        camera.applyZebraThreshold(0.5f);
        camera.applyZebraColor(0xFFFF0000);
        assertEquals(0.5f, tools.getZebraThreshold(), 1e-6f);
        assertEquals(0xFFFF0000, tools.getZebraColor());

        camera.applyZebraThreshold(null);
        camera.applyZebraColor(null);
        assertEquals(0.7f, tools.getZebraThreshold(), 1e-6f);
        assertEquals(0xFF00FF00, tools.getZebraColor());
    }

    /** Without a layout, zebras start at 95% in the theme's accent. */
    @Test
    public void theZebrasDefaultToTheThemesAccent() {
        CameraView camera = new CameraView(activity);
        ExposureTools tools = child(camera);
        assertEquals(ExposureTools.DEFAULT_ZEBRA_THRESHOLD, tools.getZebraThreshold(), 0f);
        assertEquals(PreviewGrid.themeColor(activity, android.R.attr.colorAccent,
                ExposureTools.FALLBACK_ZEBRA_COLOR), tools.getZebraColor());
    }

    /** The listeners reach the sampler, which samples only while one is set. */
    @Test
    public void theListenersStartAndStopTheSampler() {
        CameraView camera = new CameraView(activity);
        ExposureTools tools = child(camera);
        assertFalse(tools.isSampling());

        camera.setOnHistogramListener(histogram -> { });
        assertTrue(tools.isSampling());
        camera.setOnHistogramListener(null);
        camera.setOnWaveformListener(waveform -> { });
        assertTrue(tools.isSampling());
        camera.setOnWaveformListener(null);

        assertFalse(tools.isSampling());
    }



    // ---------- Helpers ----------

    /** A grey ramp {@code width} wide, from black to white, {@code height} rows deep. */
    private static int[] ramp(int width, int height) {
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int level = width == 1 ? 0 : Math.round(x * 255f / (width - 1));
                pixels[y * width + x] = Color.rgb(level, level, level);
            }
        }
        return pixels;
    }

    private ExposureTools attach(Matrix transform) {
        return attach(transform, WIDTH, HEIGHT);
    }

    /** Tools over a ramp preview of the given size, laid out and shown in a window. */
    private ExposureTools attach(Matrix transform, int width, int height) {
        FrameLayout parent = new FrameLayout(activity);
        TextureView preview = new TextureView(activity);
        ExposureTools tools = new ExposureTools(activity);
        parent.addView(preview);
        parent.addView(tools);
        activity.setContentView(parent);
        parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        parent.layout(0, 0, width, height);
        if (transform != null) {
            preview.setTransform(transform);
        }
        tools.setPreview(preview);
        return tools;
    }

    /**
     * Waits for the worker to finish the sample it was given, which posts its numbers to the
     * main thread, without running the main thread.
     */
    private static void awaitWorker(ExposureTools tools) throws Exception {
        Field field = ExposureTools.class.getDeclaredField("mWorkerThread");
        field.setAccessible(true);
        HandlerThread worker = (HandlerThread) field.get(tools);
        assertNotNull("no sample was taken", worker);
        shadowOf(worker.getLooper()).idle();
    }

    /** Runs the main looper until the condition holds, while the worker works. */
    private static void await(BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + WORK_TIMEOUT_MILLIS;
        while (true) {
            ShadowLooper.idleMainLooper();
            if (condition.getAsBoolean()) {
                return;
            }
            if (System.currentTimeMillis() > deadline) {
                fail("the worker never finished");
            }
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted");
            }
        }
    }

    private static ExposureTools child(CameraView camera) {
        for (int i = 0; i < camera.getChildCount(); i++) {
            if (camera.getChildAt(i) instanceof ExposureTools) {
                return (ExposureTools) camera.getChildAt(i);
            }
        }
        throw new AssertionError("no exposure tools");
    }
}
