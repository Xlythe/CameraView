package com.xlythe.view.camera;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.TextureView;
import android.view.View;

import androidx.annotation.ColorInt;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

/**
 * Focus peaking, which {@link CameraView} draws over its preview: the edges in focus, marked in a
 * colour, as pro cameras show them while focusing by hand.
 *
 * <p>Many times a second it takes what the preview shows at a reduced size, and marks the pixels
 * where brightness changes sharply from one pixel to the next, which only an edge in focus does.
 * The marks are worked out off the main thread, and nothing is sampled while the view is hidden.
 * It reads the preview's own texture, so it is the same for every backend and never reaches a
 * picture or a recording.</p>
 */
final class FocusPeaking extends View {
    private static final String TAG = ICameraModule.TAG;

    /**
     * The shortest time between two samples of the preview: twenty a second, so the marks keep up
     * with a moving scene.
     */
    private static final long SAMPLE_INTERVAL_MILLIS = 50;

    /** The widest a sample is, so the work stays small on a large preview. */
    private static final int MAX_SAMPLE_WIDTH = 480;

    /**
     * How sharp an edge has to be to be marked: the sum of the horizontal and vertical Sobel
     * responses on 0 to 255 brightness. A step of about 50 between neighbouring pixels reaches it.
     */
    @VisibleForTesting
    static final int EDGE_THRESHOLD = 200;

    /** The colour edges are marked in when the theme has no accent. */
    @ColorInt
    static final int FALLBACK_COLOR = 0xFFFF4081;

    /** Draws the marks, scaled up from the sample with filtering so they don't look blocky. */
    private final Paint mPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    /** Turns a sample's pixels into the preview's, the way the preview's texture is drawn. */
    private final Matrix mDrawMatrix = new Matrix();

    /** The preview whose texture is sampled, or null before it is given. */
    @Nullable private TextureView mPreview;

    /** The colour edges are marked in. */
    @ColorInt private int mColor;

    /** Whether peaking is on, which with the view shown is when it samples. */
    private boolean mEnabled;

    /** When the last sample was taken, in uptime milliseconds. Main thread. */
    private long mLastSampleMillis;

    /** Whether a sample is being worked on, so the next waits for it. Main thread. */
    private boolean mBusy;

    /** The preview at the sample size, filled on the main thread. */
    @Nullable private Bitmap mSample;

    /** The sample's pixels, handed to the worker. */
    @Nullable private int[] mPixels;

    /** The marks being shown, or null before the first. Main thread. */
    @Nullable private Bitmap mMarks;

    /** The marks the worker fills next, swapped with {@link #mMarks} once done. */
    @Nullable private Bitmap mSpareMarks;

    /** The thread the marks are worked out on, while peaking is on. */
    @Nullable private HandlerThread mWorkerThread;

    /** Posts to {@link #mWorkerThread}. */
    @Nullable private Handler mWorker;

    /** Posts finished marks back to the main thread. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    FocusPeaking(@NonNull Context context) {
        super(context);
        mColor = PreviewGrid.themeColor(context, android.R.attr.colorAccent, FALLBACK_COLOR);
        // The marks are drawn over the preview but never take a touch from it.
        setClickable(false);
        setFocusable(false);
        setWillNotDraw(false);
    }

    /** The preview to sample. */
    @MainThread
    void setPreview(@Nullable TextureView preview) {
        mPreview = preview;
    }

    /** The colour edges are marked in, as given or from the theme. */
    @MainThread
    void setColor(@ColorInt int color) {
        mColor = color;
        mMarks = null;
        invalidate();
    }

    @ColorInt
    int getColor() {
        return mColor;
    }

    /** Turns peaking on or off. Off, the marks go and the worker thread with them. */
    @MainThread
    void setPeakingEnabled(boolean enabled) {
        if (mEnabled == enabled) {
            return;
        }
        mEnabled = enabled;
        if (!enabled) {
            stopWorker();
            mMarks = null;
            invalidate();
        }
    }

    boolean isPeakingEnabled() {
        return mEnabled;
    }

    /**
     * Called for each frame the preview shows: takes a sample when one is due, peaking is on, the
     * view is shown and no sample is still being worked on.
     */
    @MainThread
    void onPreviewFrame() {
        TextureView preview = mPreview;
        long now = SystemClock.uptimeMillis();
        if (!mEnabled || mBusy || preview == null || !preview.isAvailable()
                || !isShown() || getWidth() == 0 || getHeight() == 0
                || now - mLastSampleMillis < SAMPLE_INTERVAL_MILLIS) {
            return;
        }
        mLastSampleMillis = now;
        int width = Math.min(MAX_SAMPLE_WIDTH, preview.getWidth());
        int height = Math.max(1, preview.getHeight() * width / Math.max(1, preview.getWidth()));
        if (width < 3 || height < 3) {
            return;
        }
        if (mSample == null || mSample.getWidth() != width || mSample.getHeight() != height) {
            mSample = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            mPixels = new int[width * height];
            mSpareMarks = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            mMarks = null;
        }
        Bitmap sample;
        try {
            sample = preview.getBitmap(mSample);
        } catch (RuntimeException error) {
            Log.w(TAG, "The preview could not be sampled for focus peaking", error);
            return;
        }
        if (sample == null || mPixels == null || mSpareMarks == null) {
            return;
        }
        sample.getPixels(mPixels, 0, width, 0, 0, width, height);
        Handler worker = startWorker();
        int[] pixels = mPixels;
        Bitmap marks = mSpareMarks;
        int color = mColor;
        mBusy = true;
        worker.post(() -> {
            mark(pixels, width, height, color);
            marks.setPixels(pixels, 0, width, 0, 0, width, height);
            mMainHandler.post(() -> onMarked(marks, width, height));
        });
    }

    /** Shows marks the worker finished, if peaking is still on and the sample size the same. */
    @MainThread
    private void onMarked(@NonNull Bitmap marks, int width, int height) {
        mBusy = false;
        if (!mEnabled || marks != mSpareMarks) {
            return;
        }
        mSpareMarks = mMarks != null && mMarks.getWidth() == width
                && mMarks.getHeight() == height
                ? mMarks : Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        mMarks = marks;
        invalidate();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        Bitmap marks = mMarks;
        TextureView preview = mPreview;
        if (!mEnabled || marks == null || preview == null) {
            return;
        }
        // The sample is the texture without the view's transform, as TextureView#getBitmap
        // reads it, so it is drawn stretched to the preview and then through that transform.
        mDrawMatrix.setScale((float) preview.getWidth() / marks.getWidth(),
                (float) preview.getHeight() / marks.getHeight());
        mDrawMatrix.postConcat(preview.getTransform(null));
        mDrawMatrix.postTranslate(preview.getLeft() - getLeft(), preview.getTop() - getTop());
        canvas.drawBitmap(marks, mDrawMatrix, mPaint);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopWorker();
    }

    @MainThread
    @NonNull
    private Handler startWorker() {
        if (mWorker == null) {
            mWorkerThread = new HandlerThread("FocusPeaking");
            mWorkerThread.start();
            mWorker = new Handler(mWorkerThread.getLooper());
        }
        return mWorker;
    }

    @MainThread
    private void stopWorker() {
        if (mWorkerThread != null) {
            // Anything still queued would be dropped on its return anyway.
            mWorkerThread.quit();
            mWorkerThread = null;
            mWorker = null;
        }
        // A sample in flight is dropped when it comes back, and the next one starts afresh.
        mBusy = false;
        mSpareMarks = null;
        mSample = null;
    }

    /**
     * Turns a sample, in place, into its marks: the colour where an edge is sharp enough, and
     * transparent everywhere else, the outermost pixels included.
     */
    @VisibleForTesting
    @WorkerThread
    static void mark(@NonNull int[] pixels, int width, int height, @ColorInt int color) {
        int[] luma = new int[pixels.length];
        for (int i = 0; i < pixels.length; i++) {
            int pixel = pixels[i];
            // Rec. 601 weights in integer arithmetic: 77, 150 and 29 out of 256.
            luma[i] = (77 * Color.red(pixel) + 150 * Color.green(pixel)
                    + 29 * Color.blue(pixel)) >> 8;
        }
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int i = y * width + x;
                if (x == 0 || y == 0 || x == width - 1 || y == height - 1) {
                    pixels[i] = Color.TRANSPARENT;
                    continue;
                }
                int above = i - width;
                int below = i + width;
                int horizontal = (luma[above + 1] + 2 * luma[i + 1] + luma[below + 1])
                        - (luma[above - 1] + 2 * luma[i - 1] + luma[below - 1]);
                int vertical = (luma[below - 1] + 2 * luma[below] + luma[below + 1])
                        - (luma[above - 1] + 2 * luma[above] + luma[above + 1]);
                pixels[i] = Math.abs(horizontal) + Math.abs(vertical) >= EDGE_THRESHOLD
                        ? color : Color.TRANSPARENT;
            }
        }
    }
}
