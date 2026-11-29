package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.Gainmap;
import android.graphics.Rect;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Debug;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.RequiresApi;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.rules.ActivityScenarioRule;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.HdrDeviceEvidence;
import com.xlythe.view.camera.test.CameraTestActivity;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Large HDR pictures in MediaView, zoomed in until they are drawn from tiles, and panned: each
 * tile keeps what makes the picture HDR - its gain map, or its 10-bit HLG or PQ colour space -
 * the window stays in HDR colour mode, there is no seam where tiles meet, and the pixels held stay
 * within LargeImageView's budget.
 *
 * <p>The pictures are made here: a 50 MP 10-bit PQ HEIC and the same in HLG, written by
 * {@link HdrHeifWriter} with the platform's HEVC encoder and muxer, and an Ultra HDR JPEG taken
 * with the library at {@link CameraView.Quality#MAX}, without flash or shutter sound.</p>
 */
@RunWith(AndroidJUnit4.class)
public class HdrLargeStillsDeviceTest {
    private static final String TAG = "HdrLargeStills";

    /** The HEIC's width: 16 tiles of 512. */
    private static final int WIDTH = 8192;
    /** Its height: 12 tiles, which makes 50 MP. */
    private static final int HEIGHT = 6144;

    /** How long a step is given. */
    private static final long TIMEOUT_MILLIS = 30_000;

    /** The step across a tile boundary, over the steps beside it, that counts as a seam. */
    private static final int SEAM_TOLERANCE = 6;

    @Rule
    public final ActivityScenarioRule<ViewerTestActivity> mActivity =
            new ActivityScenarioRule<>(ViewerTestActivity.class);

    private Context mContext;
    private ActivityScenario<ViewerTestActivity> mScenario;
    private File mDirectory;

    @Before
    public void setUp() {
        mContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
        mScenario = mActivity.getScenario();
        mDirectory = new File(mContext.getCacheDir(), "hdr-stills");
        assertTrue(mDirectory.isDirectory() || mDirectory.mkdirs());
    }

    @Test
    public void aLargePqHeicTilesInPq() throws Exception {
        // Checked here: the named colour space below does not exist before Android 14.
        assumeTrue("HDR colour spaces arrived in Android 14", Build.VERSION.SDK_INT >= 34);
        // Tagged by nclx alone, as most HDR HEICs are, which the library reads itself.
        tilesInItsColourSpace("pq", MediaFormat.COLOR_TRANSFER_ST2084, ColorSpace.Named.BT2020_PQ,
                HeifColour.Boxes.NCLX);
    }

    @Test
    public void aLargeHlgHeicTilesInHlg() throws Exception {
        assumeTrue("HDR colour spaces arrived in Android 14", Build.VERSION.SDK_INT >= 34);
        // With an ICC profile as well, which the platform's decoder applies.
        tilesInItsColourSpace("hlg", MediaFormat.COLOR_TRANSFER_HLG, ColorSpace.Named.BT2020_HLG,
                HeifColour.Boxes.BOTH);
    }

    @Test
    public void aFullSizeUltraHdrPictureTilesWithItsGainMap() throws Exception {
        assumeTrue("gain maps arrived in Android 14", Build.VERSION.SDK_INT >= 34);
        File picture = new File(mDirectory, "ultrahdr-max.jpg");
        boolean taken = takeUltraHdr(picture);
        assumeTrue("this camera takes no Ultra HDR pictures", taken);
        keep(picture);
        BitmapFactory.Options bounds = bounds(picture);
        Log.i(TAG, "ultrahdr: " + picture.length() + " bytes, " + bounds.outWidth + "x"
                + bounds.outHeight);
        Bitmap whole = BitmapFactory.decodeFile(picture.getPath());
        boolean gainmap = whole != null && whole.hasGainmap();
        if (whole != null) {
            whole.recycle();
        }
        assertTrue("the camera's Ultra HDR picture has no gain map", gainmap);

        // Starting the camera's activity ended the viewer's, so it is started again.
        try (ActivityScenario<ViewerTestActivity> viewer =
                     ActivityScenario.launch(ViewerTestActivity.class)) {
            mScenario = viewer;
            MediaView view = show(picture);
            LargeImageView image = imageOf(view);
            zoomToTileCorner(image, "ultrahdr");
            AtomicBoolean fits = new AtomicBoolean();
            onMain(() -> fits.set(image.getBase() != null
                    && image.getBase().getWidth() >= bounds.outWidth));
            assumeTrue("this camera's largest picture fits in the base, so nothing is tiled",
                    !fits.get());
            verify(view, image, "ultrahdr-zoomed", null, true);
            pan(image, "ultrahdr");
            verify(view, image, "ultrahdr-panned", null, true);
            remove(view);
        }
    }

    @RequiresApi(34)
    private void tilesInItsColourSpace(String name, int transfer, ColorSpace.Named colorSpace,
            HeifColour.Boxes boxes) throws Exception {
        assumeTrue("HDR colour spaces arrived in Android 14", Build.VERSION.SDK_INT >= 34);
        assumeTrue("no HEVC encoder here codes Main 10 from P010",
                HdrHeifWriter.encoder() != null);
        logColourBoxes(name, transfer);
        File heic = new File(mDirectory, name + "-50mp.heic");
        long start = SystemClock.elapsedRealtime();
        String encoder = HdrHeifWriter.write(heic, WIDTH, HEIGHT, transfer, boxes);
        BitmapFactory.Options bounds = bounds(heic);
        Log.i(TAG, name + ": wrote " + heic.length() + " bytes with " + encoder + " in "
                + (SystemClock.elapsedRealtime() - start) + " ms; decodes as " + bounds.outWidth
                + "x" + bounds.outHeight + " " + bounds.outConfig + " " + bounds.outColorSpace
                + " " + bounds.outMimeType);
        assertEquals(WIDTH, bounds.outWidth);
        assertEquals(HEIGHT, bounds.outHeight);
        if (boxes != HeifColour.Boxes.NCLX) {
            assertEquals(name + " does not decode in its colour space",
                    ColorSpace.get(colorSpace), bounds.outColorSpace);
        }

        MediaView view = show(heic);
        LargeImageView image = imageOf(view);
        zoomToTileCorner(image, name);
        verify(view, image, name + "-zoomed", ColorSpace.get(colorSpace), false);
        assertNoSeam(image, name + "-zoomed");
        pan(image, name);
        verify(view, image, name + "-panned", ColorSpace.get(colorSpace), false);
        remove(view);
        keep(heic);
        heic.delete();
    }

    /**
     * Logs what a small HEIC decodes as with each set of colour boxes, which shows what Android
     * reads a HEIF's colour from.
     */
    private void logColourBoxes(String name, int transfer) throws Exception {
        for (HeifColour.Boxes boxes : HeifColour.Boxes.values()) {
            File small = new File(mDirectory, name + "-" + boxes + ".heic");
            HdrHeifWriter.write(small, 1024, 512, transfer, boxes);
            BitmapFactory.Options bounds = bounds(small);
            String region;
            try {
                BitmapRegionDecoder decoder =
                        BitmapRegionDecoder.newInstance(small.getPath());
                Bitmap tile = decoder.decodeRegion(new Rect(0, 0, 256, 256),
                        null);
                region = tile.getConfig() + " " + tile.getColorSpace();
                tile.recycle();
                decoder.recycle();
            } catch (Exception e) {
                region = "failed: " + e;
            }
            Log.i(TAG, name + " with " + boxes + ": " + small.length() + " bytes; decodes as "
                    + bounds.outConfig + " " + bounds.outColorSpace + "; a region as " + region);
            keep(small);
            small.delete();
        }
    }

    /**
     * Checks what the base and every tile were decoded into, the window, the compositor and the
     * budget, and keeps a screenshot.
     *
     * @param colorSpace the colour space each must be in, or null for any
     * @param gainmaps whether each must carry a gain map
     */
    @RequiresApi(34)
    private void verify(MediaView view, LargeImageView image, String label,
            ColorSpace colorSpace, boolean gainmaps) throws Exception {
        AtomicReference<String> report = new AtomicReference<>();
        AtomicInteger tiles = new AtomicInteger();
        AtomicInteger fineTiles = new AtomicInteger();
        AtomicInteger wrong = new AtomicInteger();
        AtomicLong peak = new AtomicLong();
        AtomicLong budget = new AtomicLong();
        AtomicLong gainmapBytes = new AtomicLong();
        AtomicLong tileBytes = new AtomicLong();
        AtomicInteger mode = new AtomicInteger();
        AtomicBoolean holding = new AtomicBoolean();
        onMain(() -> {
            StringBuilder text = new StringBuilder();
            Bitmap base = image.getBase();
            text.append("base ").append(describe(base));
            if (!matches(base, colorSpace, gainmaps)) {
                wrong.incrementAndGet();
            }
            List<Bitmap> bitmaps = image.getTileBitmaps();
            tiles.set(bitmaps.size());
            fineTiles.set(image.getTileCount(1));
            for (int i = 0; i < bitmaps.size(); i++) {
                Bitmap tile = bitmaps.get(i);
                text.append("\n  tile ").append(i).append(": ").append(describe(tile));
                tileBytes.addAndGet(tile.getAllocationByteCount());
                if (tile.hasGainmap()) {
                    gainmapBytes.addAndGet(
                            tile.getGainmap().getGainmapContents().getAllocationByteCount());
                }
                if (!matches(tile, colorSpace, gainmaps)) {
                    wrong.incrementAndGet();
                }
            }
            if (base != null && base.hasGainmap()) {
                gainmapBytes.addAndGet(
                        base.getGainmap().getGainmapContents().getAllocationByteCount());
            }
            peak.set(image.getPeakPixels());
            budget.set(image.getBudgetPixels());
            mode.set(activity().getWindow().getColorMode());
            holding.set(view.isHoldingHdr());
            report.set(text.toString());
            logWindow(label);
        });
        for (String line : report.get().split("\n")) {
            Log.i(TAG, label + ": " + line);
        }
        Log.i(TAG, String.format(Locale.US, "%s: %d tiles (%d at full detail); peak %d pixels"
                        + " of a %d budget (%.1f MB at 4 bytes); tiles %.1f MB, gain maps %.1f MB;"
                        + " native heap %.1f MB; window colour mode %d, holding %b",
                label, tiles.get(), fineTiles.get(), peak.get(), budget.get(),
                budget.get() * 4 / 1e6, tileBytes.get() / 1e6, gainmapBytes.get() / 1e6,
                Debug.getNativeHeapAllocatedSize() / 1e6, mode.get(), holding.get()));
        HdrDeviceEvidence.compositor(TAG, label);
        HdrDeviceEvidence.screenshot("still-" + label);
        assertTrue(label + ": nothing was drawn from tiles", fineTiles.get() > 0);
        assertEquals(label + ": tiles that lost what made them HDR", 0, wrong.get());
        assertTrue(label + ": held " + peak.get() + " pixels, over the budget of "
                + budget.get(), peak.get() <= budget.get());
        if (isHdrDisplay()) {
            assertTrue(label + ": the window was let go of", holding.get());
            assertEquals(ActivityInfo.COLOR_MODE_HDR, mode.get());
        }
    }

    @RequiresApi(34)
    private static boolean matches(Bitmap bitmap, ColorSpace colorSpace, boolean gainmap) {
        if (bitmap == null) {
            return false;
        }
        if (colorSpace != null && (bitmap.getConfig() != Bitmap.Config.RGBA_1010102
                || !colorSpace.equals(bitmap.getColorSpace()))) {
            return false;
        }
        return !gainmap || bitmap.hasGainmap();
    }

    @RequiresApi(34)
    private static String describe(Bitmap bitmap) {
        if (bitmap == null) {
            return "none";
        }
        String text = bitmap.getWidth() + "x" + bitmap.getHeight() + " " + bitmap.getConfig()
                + " " + (bitmap.getColorSpace() == null ? "-" : bitmap.getColorSpace().getName());
        if (bitmap.hasGainmap()) {
            Gainmap gainmap = bitmap.getGainmap();
            Bitmap contents = gainmap.getGainmapContents();
            text += ", gain map " + contents.getWidth() + "x" + contents.getHeight() + " "
                    + contents.getConfig();
        }
        return text;
    }

    /**
     * Zooms all the way in, with the corner where four tiles meet in the middle of the view, and
     * waits for the tiles.
     */
    private void zoomToTileCorner(LargeImageView image, String label) throws Exception {
        onMain(() -> {
            Viewport viewport = image.mViewport;
            viewport.scaleTo(viewport.getMaxScale(), image.getWidth() / 2f,
                    image.getHeight() / 2f);
            float[] corner = tileCorner(image);
            viewport.moveTo(image.getWidth() / 2f - corner[0] * viewport.getScale(),
                    image.getHeight() / 2f - corner[1] * viewport.getScale());
            image.invalidate();
        });
        awaitTiles(image, label);
    }

    /**
     * A stored pixel where four full-detail tiles meet: two tiles right of the one nearest the
     * middle, since the picture's own quarters change colour across its middle.
     */
    private static float[] tileCorner(LargeImageView image) {
        float span = Tiles.TILE_SIZE;
        float x = (Math.round(image.mViewport.scaledWidth() / image.mViewport.getScale() / 2
                / span) + 2) * span;
        float y = Math.round(image.mViewport.scaledHeight() / image.mViewport.getScale() / 2
                / span) * span;
        return new float[] {x, y};
    }

    /** Drags across the picture three times, as a finger would, and waits for the tiles. */
    private void pan(LargeImageView image, String label) throws Exception {
        for (int i = 0; i < 3; i++) {
            drag(image, -350, -250);
        }
        awaitTiles(image, label + "-pan");
    }

    /** Waits until the tile count has held still for a second. */
    private void awaitTiles(LargeImageView image, String label) throws Exception {
        long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
        int last = -1;
        long stableSince = System.currentTimeMillis();
        while (System.currentTimeMillis() < deadline) {
            AtomicInteger count = new AtomicInteger();
            onMain(() -> {
                image.invalidate();
                count.set(image.getTileCount(1));
            });
            if (count.get() != last) {
                last = count.get();
                stableSince = System.currentTimeMillis();
            } else if (last > 0 && System.currentTimeMillis() - stableSince > 1000) {
                return;
            }
            Thread.sleep(100);
        }
        Log.w(TAG, label + ": the tiles never settled; " + last + " at full detail");
    }

    /**
     * Checks the screenshot across the tile boundaries through the middle of the view: the
     * picture's ramp changes by under a code value per screen pixel there, so a step across a
     * boundary larger than the steps beside it is a seam.
     */
    private void assertNoSeam(LargeImageView image, String label) {
        int[] location = new int[2];
        AtomicReference<float[]> boundary = new AtomicReference<>();
        onMain(() -> {
            image.getLocationOnScreen(location);
            float[] corner = tileCorner(image);
            Viewport viewport = image.mViewport;
            boundary.set(new float[] {viewport.getX() + corner[0] * viewport.getScale(),
                    viewport.getY() + corner[1] * viewport.getScale()});
        });
        Bitmap screen = InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .takeScreenshot();
        int bx = location[0] + Math.round(boundary.get()[0]);
        int by = location[1] + Math.round(boundary.get()[1]);
        int worst = 0;
        int worstBeside = 0;
        // Along rows above and below the corner, across the vertical boundary.
        for (int dy = -200; dy <= 200; dy += 20) {
            int y = by + dy;
            if (Math.abs(dy) < 4) {
                continue;
            }
            worst = Math.max(worst, step(screen, bx - 1, y, bx + 1, y));
            worstBeside = Math.max(worstBeside, step(screen, bx - 41, y, bx - 39, y));
        }
        // Along columns beside the corner, across the horizontal boundary.
        for (int dx = -200; dx <= 200; dx += 20) {
            int x = bx + dx;
            if (Math.abs(dx) < 4) {
                continue;
            }
            worst = Math.max(worst, step(screen, x, by - 1, x, by + 1));
            worstBeside = Math.max(worstBeside, step(screen, x, by - 41, x, by - 39));
        }
        Log.i(TAG, label + ": largest step across a tile boundary " + worst
                + ", beside one " + worstBeside + " (screen " + bx + ", " + by + ")");
        assertTrue(label + ": a seam where tiles meet, a step of " + worst + " where the"
                + " picture steps " + worstBeside, worst <= worstBeside + SEAM_TOLERANCE);
    }

    /** The largest channel difference between two screen pixels. */
    private static int step(Bitmap screen, int x0, int y0, int x1, int y1) {
        int a = screen.getPixel(x0, y0);
        int b = screen.getPixel(x1, y1);
        return Math.max(Math.abs(Color.red(a) - Color.red(b)), Math.max(
                Math.abs(Color.green(a) - Color.green(b)),
                Math.abs(Color.blue(a) - Color.blue(b))));
    }

    /** Takes an Ultra HDR picture at the largest size, without flash or shutter sound. */
    private boolean takeUltraHdr(File picture) throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                camera.setShutterSoundEnabled(false);
                camera.setFlash(CameraView.Flash.OFF);
                camera.setQuality(CameraView.Quality.MAX);
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override
                            public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override
                            public void onCameraClosed() {}
                        });
                if (camera.isOpen()) {
                    opened.countDown();
                } else {
                    camera.open();
                }
            });
            assertTrue("the camera never opened", opened.await(20, TimeUnit.SECONDS));
            CameraView camera = held.get();
            AtomicBoolean supported = new AtomicBoolean();
            scenario.onActivity(activity -> {
                supported.set(camera.isPictureFormatSupported(
                        CameraView.PictureFormat.ULTRA_HDR));
                if (supported.get()) {
                    camera.setPictureFormat(CameraView.PictureFormat.ULTRA_HDR);
                }
            });
            if (!supported.get()) {
                return false;
            }
            SystemClock.sleep(2000);
            try {
                CountDownLatch pictured = new CountDownLatch(1);
                AtomicBoolean saved = new AtomicBoolean();
                scenario.onActivity(activity -> {
                    camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                        @Override
                        public void onImageConfirmation() {}

                        @Override
                        public void onImageCaptured(File file) {
                            saved.set(true);
                            pictured.countDown();
                        }

                        @Override
                        public void onFailure() {
                            pictured.countDown();
                        }
                    });
                    camera.takePicture(picture);
                });
                assertTrue("the capture never reported", pictured.await(30, TimeUnit.SECONDS));
                assertTrue("the capture failed", saved.get());
                return true;
            } finally {
                scenario.onActivity(activity -> activity.getCameraView().close());
            }
        }
    }

    /** Copies a file made here to the test's external files, where the run script collects it. */
    private void keep(File file) throws IOException {
        File directory = new File(mContext.getExternalFilesDir(null), "hdr-stills");
        assertTrue(directory.isDirectory() || directory.mkdirs());
        try (InputStream in = new FileInputStream(file);
                OutputStream out = new FileOutputStream(
                        new File(directory, file.getName()))) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
    }

    private static BitmapFactory.Options bounds(File file) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), options);
        return options;
    }

    private MediaView show(File file) throws InterruptedException {
        AtomicReference<MediaView> created = new AtomicReference<>();
        onMain(() -> {
            MediaView view = new MediaView(activity());
            activity().getRoot().addView(view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            view.setFile(file);
            created.set(view);
        });
        MediaView view = created.get();
        assertTrue(file.getName() + " did not show", waitFor(() ->
                view.getContentView() instanceof LargeImageView
                        && ((LargeImageView) view.getContentView()).getBase() != null));
        Thread.sleep(1000);
        return view;
    }

    private LargeImageView imageOf(MediaView view) {
        AtomicReference<LargeImageView> image = new AtomicReference<>();
        onMain(() -> image.set((LargeImageView) view.getContentView()));
        return image.get();
    }

    /** Drags across a view, from its middle, as a finger would. */
    private void drag(View view, int dx, int dy) {
        int[] location = new int[2];
        AtomicInteger width = new AtomicInteger();
        AtomicInteger height = new AtomicInteger();
        onMain(() -> {
            view.getLocationOnScreen(location);
            width.set(view.getWidth());
            height.set(view.getHeight());
        });
        float x = location[0] + width.get() / 2f;
        float y = location[1] + height.get() / 2f;
        long down = SystemClock.uptimeMillis();
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0));
        for (int i = 1; i <= 12; i++) {
            inject(MotionEvent.obtain(down, down + i * 40L, MotionEvent.ACTION_MOVE,
                    x + dx * i / 12f, y + dy * i / 12f, 0));
        }
        // Held still before lifting, so it pans rather than flings.
        inject(MotionEvent.obtain(down, down + 900, MotionEvent.ACTION_MOVE, x + dx, y + dy, 0));
        inject(MotionEvent.obtain(down, down + 1000, MotionEvent.ACTION_UP, x + dx, y + dy, 0));
        SystemClock.sleep(600);
    }

    private static void inject(MotionEvent event) {
        InstrumentationRegistry.getInstrumentation().getUiAutomation().injectInputEvent(event,
                true);
        event.recycle();
    }

    private boolean isHdrDisplay() {
        AtomicBoolean hdr = new AtomicBoolean();
        onMain(() -> {
            Display display = activity().getWindow().getDecorView().getDisplay();
            hdr.set(display != null && display.isHdr());
        });
        return hdr.get();
    }

    private void remove(View view) {
        onMain(() -> activity().getRoot().removeView(view));
    }

    private void logWindow(String label) {
        Display display = activity().getWindow().getDecorView().getDisplay();
        Log.i(TAG, label + ": windowColorMode=" + activity().getWindow().getColorMode()
                + " hdrSdrRatio=" + (Build.VERSION.SDK_INT >= 34 && display != null
                        ? display.getHdrSdrRatio() : -1f));
    }

    private ViewerTestActivity activity() {
        AtomicReference<ViewerTestActivity> activity = new AtomicReference<>();
        mScenario.onActivity(activity::set);
        return activity.get();
    }

    private void onMain(Runnable runnable) {
        mScenario.onActivity(activity -> runnable.run());
    }

    private interface Condition {
        boolean met();
    }

    private boolean waitFor(Condition condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            AtomicBoolean met = new AtomicBoolean();
            mScenario.onActivity(activity -> met.set(condition.met()));
            if (met.get()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }
}
