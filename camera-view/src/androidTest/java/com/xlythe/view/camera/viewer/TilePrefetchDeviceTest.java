package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.FrameMetrics;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.Window;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.test.ext.junit.rules.ActivityScenarioRule;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * How smoothly LargeImageView pans and flings across a 50 MP JPEG made on the device, at one
 * screen pixel per picture pixel: the frames that miss their deadline, and how long a newly shown
 * area stays soft before its tiles land. Also how fast one and two threads decode the picture's
 * tiles. It asserts only that the picture showed; the numbers are logged under TilePrefetch for
 * a person to compare between builds.
 */
@RunWith(AndroidJUnit4.class)
public class TilePrefetchDeviceTest {
    private static final String TAG = "TilePrefetch";

    /** The picture's size: 50.3 MP. */
    private static final int WIDTH = 8192;
    private static final int HEIGHT = 6144;

    /** How often a finger's position is sent, as a touchscreen reports it. */
    private static final long EVENT_MILLIS = 16;

    @Rule
    public final ActivityScenarioRule<ViewerTestActivity> mActivity =
            new ActivityScenarioRule<>(ViewerTestActivity.class);

    @Test
    public void panAndFlingOnOneThread() throws Exception {
        panAndFling(1);
    }

    @Test
    public void panAndFlingOnTwoThreads() throws Exception {
        panAndFling(2);
    }

    /**
     * Decodes the same 48 tiles on one thread, on two sharing one decoder, and on two with a
     * decoder each, twice over, and logs how long each took.
     */
    @Test
    public void decodeThroughput() throws Exception {
        File picture = picture();
        List<Rect> regions = new ArrayList<>();
        for (int row = 4; row < 10; row++) {
            for (int column = 2; column < 10; column++) {
                regions.add(new Rect(column * Tiles.TILE_SIZE, row * Tiles.TILE_SIZE,
                        (column + 1) * Tiles.TILE_SIZE, (row + 1) * Tiles.TILE_SIZE));
            }
        }
        StringBuilder report = new StringBuilder();
        // Threads and decoders, in turn.
        int[][] modes = {{1, 1}, {2, 1}, {2, 2}, {1, 1}, {2, 1}, {2, 2}};
        for (int[] mode : modes) {
            int threads = mode[0];
            DecoderRegionSource source = DecoderRegionSource.open(
                    ParcelFileDescriptor.open(picture, ParcelFileDescriptor.MODE_READ_ONLY));
            source.setMaxDecoders(mode[1]);
            ExecutorService executor = Executors.newFixedThreadPool(threads);
            try {
                long start = SystemClock.elapsedRealtime();
                List<Future<Bitmap>> decodes = new ArrayList<>();
                for (Rect region : regions) {
                    decodes.add(executor.submit(() -> source.decode(region, 1)));
                }
                for (Future<Bitmap> decode : decodes) {
                    Bitmap bitmap = decode.get();
                    assertTrue("a tile did not decode", bitmap != null);
                    bitmap.recycle();
                }
                long took = SystemClock.elapsedRealtime() - start;
                report.append(threads).append(" thread").append(threads == 1 ? "" : "s")
                        .append('/').append(mode[1]).append(" decoder")
                        .append(mode[1] == 1 ? "" : "s").append(": ").append(took)
                        .append(" ms; ");
            } finally {
                executor.shutdown();
                source.close();
            }
        }
        Log.i(TAG, "decode 48 tiles api" + Build.VERSION.SDK_INT + " cores="
                + Runtime.getRuntime().availableProcessors() + ": " + report);
    }

    private void panAndFling(int threads) throws Exception {
        assumeTrue("frame metrics need Android 7.0", Build.VERSION.SDK_INT >= 24);
        File picture = picture();
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        AtomicReference<ViewerTestActivity> host = new AtomicReference<>();
        mActivity.getScenario().onActivity(host::set);
        ViewerTestActivity activity = host.get();
        CountDownLatch loaded = new CountDownLatch(1);
        AtomicReference<LargeImageView> made = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            LargeImageView view = new LargeImageView(activity);
            view.setWorkerCount(threads);
            view.setImageLoadListener(new ImageLoadListener() {
                @Override
                public void onImageLoaded() {
                    loaded.countDown();
                }

                @Override
                public void onImageFailed() {}
            });
            activity.getRoot().removeAllViews();
            activity.getRoot().addView(view, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            view.setFile(picture);
            made.set(view);
        });
        assertTrue("the picture never showed", loaded.await(60, TimeUnit.SECONDS));
        LargeImageView view = made.get();
        // One screen pixel a picture pixel, at the picture's left edge, halfway down.
        instrumentation.runOnMainSync(() -> {
            Viewport viewport = view.mViewport;
            viewport.scaleTo(1f, view.getWidth() / 2f, view.getHeight() / 2f);
            viewport.moveTo(0, -(viewport.scaledHeight() - view.getHeight()) / 2f);
            view.invalidate();
        });
        awaitSharp(instrumentation, view, 30_000);

        Recorder recorder = new Recorder(activity.getWindow(), view);
        instrumentation.runOnMainSync(recorder::start);
        UiAutomation automation = instrumentation.getUiAutomation();
        int width = view.getWidth();
        int middle = view.getHeight() / 2;
        // Pans: six drags leftward at about 2000 px/s, each held still before it lifts so it
        // does not fling.
        for (int i = 0; i < 6; i++) {
            drag(automation, width * 0.85f, width * 0.15f, middle, 25, 8);
            SystemClock.sleep(100);
        }
        SystemClock.sleep(1000);
        Stats pan = recorder.cut();
        // Flings: three quick swipes, back the way the pans came twice and then onward again,
        // each left to run out, so none stops against the picture's edge.
        for (int i = 0; i < 3; i++) {
            boolean back = i < 2;
            drag(automation, width * (back ? 0.3f : 0.8f), width * (back ? 0.8f : 0.3f), middle,
                    6, 0);
            SystemClock.sleep(1800);
        }
        Stats fling = recorder.cut();
        instrumentation.runOnMainSync(recorder::stop);
        String line = String.format(Locale.US, "api%d threads=%d PAN %s | FLING %s",
                Build.VERSION.SDK_INT, threads, pan, fling);
        Log.i(TAG, line);
        save(line, "pan-fling-" + threads + ".txt");
        instrumentation.runOnMainSync(() -> activity.getRoot().removeAllViews());
    }

    /** Waits until every tile on screen has landed. */
    private static void awaitSharp(Instrumentation instrumentation, LargeImageView view,
            long timeoutMillis) {
        long deadline = SystemClock.uptimeMillis() + timeoutMillis;
        int[] missing = {1};
        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.runOnMainSync(() -> {
                view.invalidate();
                missing[0] = view.getMissingTileCount();
            });
            if (missing[0] == 0) {
                return;
            }
            SystemClock.sleep(50);
        }
    }

    /**
     * Drags a finger across, a move each {@link #EVENT_MILLIS}, then holds it still for a number
     * of moves before lifting.
     */
    private static void drag(UiAutomation automation, float fromX, float toX, float y, int moves,
            int holds) {
        long down = SystemClock.uptimeMillis();
        inject(automation, down, down, MotionEvent.ACTION_DOWN, fromX, y);
        for (int i = 1; i <= moves; i++) {
            SystemClock.sleep(EVENT_MILLIS);
            float x = fromX + (toX - fromX) * i / moves;
            inject(automation, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y);
        }
        for (int i = 0; i < holds; i++) {
            SystemClock.sleep(EVENT_MILLIS);
            inject(automation, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, toX, y);
        }
        inject(automation, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, toX, y);
    }

    private static void inject(UiAutomation automation, long down, long time, int action,
            float x, float y) {
        MotionEvent event = MotionEvent.obtain(down, time, action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        automation.injectInputEvent(event, false);
        event.recycle();
    }

    /**
     * The frames drawn while something moved, and how the view's sharpness went frame by frame.
     */
    @RequiresApi(24)
    private static final class Recorder implements Window.OnFrameMetricsAvailableListener,
            Choreographer.FrameCallback {
        /** The window whose frames are timed. */
        private final Window mWindow;

        /** The view whose tiles are watched. */
        private final LargeImageView mView;

        /** Where frame metrics arrive, off the main thread. */
        private final HandlerThread mThread = new HandlerThread("frame-metrics");

        /** Each frame's total time and deadline, in ns, since the last cut. */
        private final List<long[]> mFrames = new ArrayList<>();

        /** Each soft stretch's length since the last cut, in ms. */
        private final List<Long> mSoftStretches = new ArrayList<>();

        /** When the current soft stretch began, or -1 while sharp. */
        private long mSoftSince = -1;

        /** Frames sampled since the last cut, and how many of them were soft. */
        private int mSampled;

        /** Of which soft. */
        private int mSoft;

        /** Whether frames are still being sampled. */
        private boolean mRunning;

        Recorder(@NonNull Window window, @NonNull LargeImageView view) {
            mWindow = window;
            mView = view;
        }

        void start() {
            mThread.start();
            mWindow.addOnFrameMetricsAvailableListener(this, new Handler(mThread.getLooper()));
            mRunning = true;
            Choreographer.getInstance().postFrameCallback(this);
        }

        void stop() {
            mRunning = false;
            mWindow.removeOnFrameMetricsAvailableListener(this);
            mThread.quitSafely();
        }

        @Override
        public void onFrameMetricsAvailable(Window window, FrameMetrics metrics,
                int dropCountSinceLastInvocation) {
            if (metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1) {
                return;
            }
            long deadline = Build.VERSION.SDK_INT >= 31
                    ? metrics.getMetric(FrameMetrics.DEADLINE) : 16_666_667L;
            synchronized (mFrames) {
                mFrames.add(new long[] {metrics.getMetric(FrameMetrics.TOTAL_DURATION),
                        deadline});
            }
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            if (!mRunning) {
                return;
            }
            boolean soft = mView.getMissingTileCount() > 0;
            long now = SystemClock.uptimeMillis();
            synchronized (mFrames) {
                mSampled++;
                if (soft) {
                    mSoft++;
                    if (mSoftSince < 0) {
                        mSoftSince = now;
                    }
                } else if (mSoftSince >= 0) {
                    mSoftStretches.add(now - mSoftSince);
                    mSoftSince = -1;
                }
            }
            Choreographer.getInstance().postFrameCallback(this);
        }

        /** What was recorded since the last cut, and starts again. */
        @NonNull
        Stats cut() {
            synchronized (mFrames) {
                Stats stats = new Stats(new ArrayList<>(mFrames), mSampled, mSoft,
                        new ArrayList<>(mSoftStretches),
                        mSoftSince >= 0 ? SystemClock.uptimeMillis() - mSoftSince : 0);
                mFrames.clear();
                mSoftStretches.clear();
                mSampled = 0;
                mSoft = 0;
                if (mSoftSince >= 0) {
                    mSoftSince = SystemClock.uptimeMillis();
                }
                return stats;
            }
        }
    }

    /** One phase's numbers. */
    private static final class Stats {
        /** Frames drawn. */
        final int frames;

        /** Frames that took longer than their deadline. */
        final int missed;

        /** Frames that took more than twice their deadline. */
        final int missedTwice;

        /** The median and 90th and 99th percentile frame times, in ms. */
        final double p50;

        /** The 90th percentile. */
        final double p90;

        /** The 99th percentile. */
        final double p99;

        /** The share of sampled frames with a soft area, from 0 to 1. */
        final double softShare;

        /** The longest stretch that stayed soft, in ms. */
        final long longestSoft;

        /** The mean soft stretch, in ms. */
        final double meanSoft;

        Stats(@NonNull List<long[]> frameTimes, int sampled, int soft,
                @NonNull List<Long> stretches, long open) {
            frames = frameTimes.size();
            int late = 0;
            int veryLate = 0;
            List<Long> totals = new ArrayList<>();
            for (long[] frame : frameTimes) {
                totals.add(frame[0]);
                if (frame[0] > frame[1]) {
                    late++;
                }
                if (frame[0] > 2 * frame[1]) {
                    veryLate++;
                }
            }
            missed = late;
            missedTwice = veryLate;
            Collections.sort(totals);
            p50 = percentile(totals, 0.5);
            p90 = percentile(totals, 0.9);
            p99 = percentile(totals, 0.99);
            softShare = sampled == 0 ? 0 : (double) soft / sampled;
            List<Long> all = new ArrayList<>(stretches);
            if (open > 0) {
                all.add(open);
            }
            long longest = 0;
            long total = 0;
            for (long stretch : all) {
                longest = Math.max(longest, stretch);
                total += stretch;
            }
            longestSoft = longest;
            meanSoft = all.isEmpty() ? 0 : (double) total / all.size();
        }

        private static double percentile(@NonNull List<Long> sorted, double fraction) {
            if (sorted.isEmpty()) {
                return 0;
            }
            int index = Math.min(sorted.size() - 1, (int) Math.floor(fraction * sorted.size()));
            return sorted.get(index) / 1e6;
        }

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US,
                    "frames=%d missed=%d (%.1f%%) missed2x=%d p50=%.1fms p90=%.1fms p99=%.1fms "
                            + "soft=%.1f%% longestSoft=%dms meanSoft=%.0fms",
                    frames, missed, frames == 0 ? 0 : 100.0 * missed / frames, missedTwice, p50,
                    p90, p99, 100 * softShare, longestSoft, meanSoft);
        }
    }

    /**
     * A 50 MP JPEG made on the device, kept in the cache between tests: a gradient under a grid
     * and scattered rings, detail enough that a soft area shows.
     */
    @NonNull
    private static File picture() throws IOException {
        File file = new File(context().getCacheDir(), "prefetch-50mp.jpg");
        if (file.length() > 0) {
            return file;
        }
        Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.RGB_565);
        try {
            Canvas canvas = new Canvas(bitmap);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setShader(new LinearGradient(0, 0, WIDTH, HEIGHT, 0xFF1A3A8A, 0xFFE0B040,
                    Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, WIDTH, HEIGHT, paint);
            paint.setShader(null);
            paint.setStrokeWidth(3);
            for (int x = 0; x < WIDTH; x += 128) {
                paint.setColor(x % 1024 == 0 ? Color.WHITE : 0x80FFFFFF);
                canvas.drawLine(x, 0, x, HEIGHT, paint);
            }
            for (int y = 0; y < HEIGHT; y += 128) {
                paint.setColor(y % 1024 == 0 ? Color.WHITE : 0x80FFFFFF);
                canvas.drawLine(0, y, WIDTH, y, paint);
            }
            paint.setStyle(Paint.Style.STROKE);
            Random random = new Random(50);
            for (int i = 0; i < 6000; i++) {
                paint.setColor(0xFF000000 | random.nextInt(0xFFFFFF));
                paint.setStrokeWidth(2 + random.nextInt(6));
                canvas.drawCircle(random.nextInt(WIDTH), random.nextInt(HEIGHT),
                        8 + random.nextInt(120), paint);
            }
            File partial = new File(file.getPath() + ".part");
            try (FileOutputStream out = new FileOutputStream(partial)) {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out));
            }
            assertTrue(partial.renameTo(file));
        } finally {
            bitmap.recycle();
        }
        Log.i(TAG, "made " + file + ": " + file.length() + " bytes");
        return file;
    }

    private static void save(@NonNull String text, @NonNull String name) throws IOException {
        File directory = new File(context().getExternalFilesDir(null), "tile-prefetch");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Unable to make " + directory);
        }
        try (FileOutputStream out = new FileOutputStream(new File(directory, name))) {
            out.write((text + "\n").getBytes("UTF-8"));
        }
    }

    @NonNull
    private static Context context() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }
}
