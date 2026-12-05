package com.xlythe.view.camera;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.ComposeShader;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Shader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.TextureView;
import android.view.View;

import androidx.annotation.AnyThread;
import androidx.annotation.ColorInt;
import androidx.annotation.FloatRange;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.ui.Motion;

/**
 * The exposure tools {@link CameraView} offers over its preview: a histogram and a waveform
 * handed to the app as numbers, and zebra stripes and false colour drawn over the preview.
 *
 * <p>All four read what the preview shows, sampled from its texture at a reduced size and turned
 * the way the view shows it, so they are the same on every backend, ask nothing of the camera,
 * and never reach a picture or a recording. The texture is read on the main thread, as
 * TextureView requires, and the numbers and marks are worked out on a thread of their own.
 * Nothing is sampled while no tool is on, while the preview is hidden, or while the camera sends
 * no frames.</p>
 *
 * <p>The marks are chrome over the preview, so they fade in and out with the language's fade.
 * Zebras are stripes in a colour the theme gives; false colour is the published scale pros read
 * at a glance, so its colours are fixed, and the preview turns grey under it so that only the
 * scale's bands carry colour.</p>
 */
final class ExposureTools extends View {
    private static final String TAG = ICameraModule.TAG;

    /**
     * The shortest time between two samples while zebras or false colour show: twenty a second,
     * so the marks keep up with a moving scene.
     */
    @VisibleForTesting
    static final long OVERLAY_INTERVAL_MILLIS = 50;

    /** The shortest time between two reports to the app's listeners: ten a second at most. */
    @VisibleForTesting
    static final long REPORT_INTERVAL_MILLIS = 100;

    /**
     * About how many pixels a sample has: enough for marks that hold up scaled to the view, and
     * few enough to count well inside a frame.
     */
    @VisibleForTesting
    static final int SAMPLE_PIXELS = 160_000;

    /** Where zebras start when nothing says: 95% of white, highlights about to clip. */
    static final float DEFAULT_ZEBRA_THRESHOLD = 0.95f;

    /** The zebra colour when the theme has no accent. */
    @ColorInt
    static final int FALLBACK_ZEBRA_COLOR = 0xFFFF4081;

    /** How wide each zebra stripe is, in dp; the gaps between them are as wide. */
    private static final float STRIPE_DP = 4f;

    /** Red's share of Rec. 709 luma, out of 256. */
    private static final int LUMA_RED = 54;

    /** Green's share of Rec. 709 luma, out of 256. */
    private static final int LUMA_GREEN = 183;

    /** Blue's share of Rec. 709 luma, out of 256. The three add up to 256, so white is 255. */
    private static final int LUMA_BLUE = 19;

    /** Below this alpha a sampled pixel is outside the preview, and is not counted. */
    private static final int COVERED_ALPHA = 0x80;

    /** False colour for black, crushed: 2.5% of white and below. */
    @ColorInt
    @VisibleForTesting
    static final int FALSE_COLOR_CRUSHED = 0xFF8000FF;

    /** False colour for just above black, 2.5% to 4%: shadows with almost no detail left. */
    @ColorInt
    @VisibleForTesting
    static final int FALSE_COLOR_SHADOW = 0xFF0060FF;

    /** False colour for 18% grey, 38% to 42%: the level a grey card exposes to. */
    @ColorInt
    @VisibleForTesting
    static final int FALSE_COLOR_GREY = 0xFF00D000;

    /** False colour for a stop over grey, 52% to 56%: where skin sits. */
    @ColorInt
    @VisibleForTesting
    static final int FALSE_COLOR_SKIN = 0xFFFF80C0;

    /** False colour for just below white, 97% to 99%: highlights about to clip. */
    @ColorInt
    @VisibleForTesting
    static final int FALSE_COLOR_BRIGHT = 0xFFFFFF00;

    /** False colour for white, clipped: 99% and above. */
    @ColorInt
    @VisibleForTesting
    static final int FALSE_COLOR_CLIPPED = 0xFFFF0000;

    /**
     * The false-colour scale by luma level: a colour for each level in a band of the scale, and
     * 0, drawn as nothing, for the levels between. The bands are the percentages each colour's
     * comment gives, as 8-bit levels.
     */
    private static final int[] FALSE_COLORS = falseColorScale();

    /** Draws the zebra stripes, through the zebra mask. */
    private final Paint mZebraPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    /** Draws the false-colour bands, scaled up from the sample with filtering. */
    private final Paint mFalseColorPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    /** Greys the preview while false colour shows, so only the bands carry colour. */
    private final Paint mGreyPaint = new Paint();

    /** Turns a sample's pixels into this view's. */
    private final Matrix mDrawMatrix = new Matrix();

    /** How wide each zebra stripe is, in pixels. */
    private final float mStripeWidth;

    /** Posts finished samples back to the main thread. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    /**
     * Hides the marks once they have faded out, unless the fade was cut short to show them.
     * Invisible rather than gone, so the view keeps the size the samples are scaled to while the
     * listeners alone ask for them.
     */
    private final AnimatorListenerAdapter mHideWhenFaded = new AnimatorListenerAdapter() {
        /** Whether the fade now ending was cut short. */
        private boolean mCancelled;

        @Override
        public void onAnimationStart(Animator animation) {
            mCancelled = false;
        }

        @Override
        public void onAnimationCancel(Animator animation) {
            mCancelled = true;
        }

        @Override
        public void onAnimationEnd(Animator animation) {
            if (!mCancelled) {
                setVisibility(INVISIBLE);
            }
        }
    };

    /** The preview whose texture is sampled, or null before it is given. */
    @Nullable
    private TextureView mPreview;

    /** Hears each histogram, or null for none, in which case none is counted. */
    @Nullable
    private CameraView.OnHistogramListener mHistogramListener;

    /** Hears each waveform, or null for none, in which case none is counted. */
    @Nullable
    private CameraView.OnWaveformListener mWaveformListener;

    /** Whether zebra stripes show. */
    private boolean mZebraEnabled;

    /** Whether false colour shows. */
    private boolean mFalseColorEnabled;

    /** The luma at and above which zebras show, from 0 to 255. */
    private int mZebraLevel = zebraLevel(DEFAULT_ZEBRA_THRESHOLD);

    /** The fraction of white {@link #mZebraLevel} was made from, as given. */
    private float mZebraThreshold = DEFAULT_ZEBRA_THRESHOLD;

    /** The colour of the zebra stripes. */
    @ColorInt
    private int mZebraColor;

    /** When the last sample was taken, in uptime milliseconds. Main thread. */
    private long mLastSampleMillis = Long.MIN_VALUE / 2;

    /** When the last sample for the listeners was taken, in uptime milliseconds. Main thread. */
    private long mLastReportMillis = Long.MIN_VALUE / 2;

    /**
     * When the listeners were last handed numbers, in uptime milliseconds. A sample can take
     * longer to work out than the next, so numbers that arrive early wait until a report
     * interval after these, keeping the reports evenly spaced. Main thread.
     */
    private long mLastDeliveredMillis = Long.MIN_VALUE / 2;

    /**
     * The newest sample's numbers, waiting for a report interval to pass since the last, or null.
     * A newer sample replaces one still waiting. Main thread.
     */
    @Nullable
    private Sampled mPendingReport;

    /** Hands out {@link #mPendingReport} once it is due. */
    private final Runnable mDeliverPending = this::deliverPending;

    /** Whether a sample is being worked on, so the next waits for it. Main thread. */
    private boolean mBusy;

    /**
     * Counts the times the marks were cleared, so a sample taken before a clear is dropped when
     * it comes back rather than showing marks of a preview that has gone. Main thread.
     */
    private int mGeneration;

    /** The preview's texture at the sample size, filled on the main thread, read on the worker. */
    @Nullable
    private Bitmap mSample;

    /** The zebra mask being shown, opaque where zebras show, or null for none. Main thread. */
    @Nullable
    private Bitmap mZebraMask;

    /** The zebra mask the worker fills next, swapped with {@link #mZebraMask} once done. */
    @Nullable
    private Bitmap mSpareZebraMask;

    /** The false-colour bands being shown, or null for none. Main thread. */
    @Nullable
    private Bitmap mFalseColor;

    /** The false-colour bands the worker fills next, swapped with {@link #mFalseColor}. */
    @Nullable
    private Bitmap mSpareFalseColor;

    /** The shader the stripes are drawn with, made for {@link #mZebraMask}. Main thread. */
    @Nullable
    private Shader mZebraShader;

    /** The mask {@link #mZebraShader} was made for. Main thread. */
    @Nullable
    private Bitmap mZebraShaderMask;

    /** The thread samples are worked out on, while a tool is on. */
    @Nullable
    private HandlerThread mWorkerThread;

    /** Posts to {@link #mWorkerThread}. */
    @Nullable
    private Handler mWorker;

    /** What {@link #mWorkerThread} reuses from one sample to the next. */
    @Nullable
    private Scratch mScratch;

    /**
     * Counts the workers started, so a sample from one since let go is dropped when it comes
     * back rather than taken for the current worker's. Main thread.
     */
    private int mWorkerGeneration;

    ExposureTools(@NonNull Context context) {
        super(context);
        mZebraColor = PreviewGrid.themeColor(
                context, android.R.attr.colorAccent, FALLBACK_ZEBRA_COLOR);
        mStripeWidth = STRIPE_DP * context.getResources().getDisplayMetrics().density;
        ColorMatrix grey = new ColorMatrix();
        grey.setSaturation(0f);
        mGreyPaint.setColorFilter(new ColorMatrixColorFilter(grey));
        // The marks are drawn over the preview but never take a touch from it.
        setClickable(false);
        setFocusable(false);
        setWillNotDraw(false);
        setVisibility(INVISIBLE);
    }

    /** The preview to sample, which is greyed while false colour shows. */
    @MainThread
    void setPreview(@Nullable TextureView preview) {
        if (mPreview != null && mPreview != preview) {
            greyPreview(mPreview, false);
        }
        mPreview = preview;
        if (preview != null) {
            greyPreview(preview, mFalseColorEnabled);
        }
    }

    /** Counts a histogram for each report while one is given. */
    @MainThread
    void setOnHistogramListener(@Nullable CameraView.OnHistogramListener listener) {
        if (mHistogramListener == listener) {
            return;
        }
        mHistogramListener = listener;
        onToolsChanged(hasOverlay());
    }

    /** Counts a waveform for each report while one is given. */
    @MainThread
    void setOnWaveformListener(@Nullable CameraView.OnWaveformListener listener) {
        if (mWaveformListener == listener) {
            return;
        }
        mWaveformListener = listener;
        onToolsChanged(hasOverlay());
    }

    /** Shows or hides zebra stripes. */
    @MainThread
    void setZebraEnabled(boolean enabled) {
        if (mZebraEnabled == enabled) {
            return;
        }
        boolean hadOverlay = hasOverlay();
        mZebraEnabled = enabled;
        if (!enabled) {
            mZebraMask = null;
            invalidate();
        }
        onToolsChanged(hadOverlay);
    }

    boolean isZebraEnabled() {
        return mZebraEnabled;
    }

    /** Shows or hides false colour, greying the preview under it. */
    @MainThread
    void setFalseColorEnabled(boolean enabled) {
        if (mFalseColorEnabled == enabled) {
            return;
        }
        boolean hadOverlay = hasOverlay();
        mFalseColorEnabled = enabled;
        if (mPreview != null) {
            greyPreview(mPreview, enabled);
        }
        if (!enabled) {
            mFalseColor = null;
            invalidate();
        }
        onToolsChanged(hadOverlay);
    }

    boolean isFalseColorEnabled() {
        return mFalseColorEnabled;
    }

    /** Where zebras start, as a fraction of white from 0 to 1. */
    @MainThread
    void setZebraThreshold(@FloatRange(from = 0, to = 1) float threshold) {
        mZebraThreshold = Math.max(0f, Math.min(1f, threshold));
        mZebraLevel = zebraLevel(mZebraThreshold);
    }

    float getZebraThreshold() {
        return mZebraThreshold;
    }

    /** The colour of the zebra stripes. */
    @MainThread
    void setZebraColor(@ColorInt int color) {
        mZebraColor = color;
        mZebraShader = null;
        invalidate();
    }

    @ColorInt
    int getZebraColor() {
        return mZebraColor;
    }

    /**
     * Takes the marks off, as the preview they were made from goes. The next frame the camera
     * sends makes new ones.
     */
    @MainThread
    void clear() {
        mGeneration++;
        mZebraMask = null;
        mFalseColor = null;
        invalidate();
    }

    /** Whether anything asks for samples. */
    @VisibleForTesting
    boolean isSampling() {
        return mHistogramListener != null || mWaveformListener != null || hasOverlay();
    }

    /** Whether a sample is being worked on. */
    @VisibleForTesting
    boolean isBusy() {
        return mBusy;
    }

    /** The zebra mask being shown, or null for none. */
    @VisibleForTesting
    @Nullable
    Bitmap getZebraMask() {
        return mZebraMask;
    }

    /** The false-colour bands being shown, or null for none. */
    @VisibleForTesting
    @Nullable
    Bitmap getFalseColorMarks() {
        return mFalseColor;
    }

    /** Whether zebras or false colour show. */
    private boolean hasOverlay() {
        return mZebraEnabled || mFalseColorEnabled;
    }

    /**
     * Fades the marks in as the first overlay turns on and out as the last turns off, and lets
     * the worker go once no tool is on.
     */
    @MainThread
    private void onToolsChanged(boolean hadOverlay) {
        boolean overlay = hasOverlay();
        if (overlay != hadOverlay) {
            animate().cancel();
            if (overlay) {
                if (getVisibility() != VISIBLE) {
                    setAlpha(0f);
                    setVisibility(VISIBLE);
                }
                animate().alpha(1f).setDuration(Motion.FADE_MILLIS).setListener(null).start();
            } else if (getVisibility() == VISIBLE) {
                animate().alpha(0f).setDuration(Motion.FADE_MILLIS).setListener(mHideWhenFaded)
                        .start();
            }
        }
        if (!isSampling()) {
            stopWorker();
        }
    }

    /**
     * Called for each frame the preview shows: takes a sample when the marks or the listeners are
     * due one, the preview is shown, and no sample is still being worked on.
     */
    @MainThread
    void onPreviewFrame() {
        TextureView preview = mPreview;
        if (!isSampling() || mBusy || preview == null || !preview.isAvailable()
                || !preview.isShown() || getWidth() == 0 || getHeight() == 0
                || preview.getWidth() == 0 || preview.getHeight() == 0) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        boolean report = (mHistogramListener != null || mWaveformListener != null)
                && now - mLastReportMillis >= REPORT_INTERVAL_MILLIS;
        boolean mark = hasOverlay() && now - mLastSampleMillis >= OVERLAY_INTERVAL_MILLIS;
        if (!report && !mark) {
            return;
        }
        float scale = sampleScale(getWidth(), getHeight());
        int sampleWidth = Math.max(1, Math.round(preview.getWidth() * scale));
        int sampleHeight = Math.max(1, Math.round(preview.getHeight() * scale));
        int shownWidth = Math.max(1, Math.round(getWidth() * scale));
        int shownHeight = Math.max(1, Math.round(getHeight() * scale));
        if (mSample == null || mSample.getWidth() != sampleWidth
                || mSample.getHeight() != sampleHeight) {
            mSample = Bitmap.createBitmap(sampleWidth, sampleHeight, Bitmap.Config.ARGB_8888);
        }
        Bitmap sample;
        try {
            sample = preview.getBitmap(mSample);
        } catch (RuntimeException error) {
            Log.w(TAG, "The preview could not be sampled for the exposure tools", error);
            return;
        }
        if (sample == null) {
            return;
        }
        mLastSampleMillis = now;
        if (report) {
            mLastReportMillis = now;
        }
        // The sample is the texture without the view's transform, as TextureView#getBitmap reads
        // it, so it is stretched to the preview, put through that transform, and shrunk again to
        // the sample's scale of this view.
        Matrix toShown = new Matrix();
        toShown.setScale((float) preview.getWidth() / sampleWidth,
                (float) preview.getHeight() / sampleHeight);
        toShown.postConcat(preview.getTransform(null));
        toShown.postTranslate(preview.getLeft() - getLeft(), preview.getTop() - getTop());
        toShown.postScale((float) shownWidth / getWidth(), (float) shownHeight / getHeight());

        boolean histogram = report && mHistogramListener != null;
        boolean waveform = report && mWaveformListener != null;
        Bitmap zebraMask = mZebraEnabled ? spare(mSpareZebraMask, shownWidth, shownHeight) : null;
        Bitmap falseColor = mFalseColorEnabled
                ? spare(mSpareFalseColor, shownWidth, shownHeight) : null;
        mSpareZebraMask = zebraMask;
        mSpareFalseColor = falseColor;
        int zebraLevel = mZebraLevel;
        int generation = mGeneration;
        Handler worker = startWorker();
        Scratch scratch = mScratch;
        int workerGeneration = mWorkerGeneration;
        mBusy = true;
        worker.post(() -> {
            Sampled sampled = work(scratch, sample, toShown, shownWidth, shownHeight, histogram,
                    waveform, zebraMask, zebraLevel, falseColor);
            mMainHandler.post(() -> onSampled(sampled, generation, workerGeneration));
        });
    }

    /** Hands out the numbers and shows the marks a finished sample made. */
    @MainThread
    private void onSampled(@NonNull Sampled sampled, int generation, int workerGeneration) {
        if (workerGeneration != mWorkerGeneration) {
            // From a worker since let go, whose bitmaps the current worker no longer shares.
            return;
        }
        mBusy = false;
        if (sampled.histogram != null || sampled.waveform != null) {
            mPendingReport = sampled;
            deliverPending();
        }
        if (generation != mGeneration) {
            return;
        }
        if (sampled.zebraMask != null && mZebraEnabled
                && sampled.zebraMask == mSpareZebraMask) {
            mSpareZebraMask = mZebraMask;
            mZebraMask = sampled.zebraMask;
        }
        if (sampled.falseColor != null && mFalseColorEnabled
                && sampled.falseColor == mSpareFalseColor) {
            mSpareFalseColor = mFalseColor;
            mFalseColor = sampled.falseColor;
        }
        if (sampled.zebraMask != null || sampled.falseColor != null) {
            invalidate();
        }
    }

    /**
     * Hands the listeners the waiting sample's numbers, if they still listen, once a report
     * interval has passed since the last; otherwise waits until it has. When that is, is asked
     * as it runs, since a main thread that falls behind runs everything that came due at once.
     */
    @MainThread
    private void deliverPending() {
        Sampled sampled = mPendingReport;
        if (sampled == null) {
            return;
        }
        mMainHandler.removeCallbacks(mDeliverPending);
        long now = SystemClock.uptimeMillis();
        long due = mLastDeliveredMillis + REPORT_INTERVAL_MILLIS;
        if (now < due) {
            mMainHandler.postAtTime(mDeliverPending, due);
            return;
        }
        mPendingReport = null;
        mLastDeliveredMillis = now;
        if (sampled.histogram != null && mHistogramListener != null) {
            mHistogramListener.onHistogram(sampled.histogram);
        }
        if (sampled.waveform != null && mWaveformListener != null) {
            mWaveformListener.onWaveform(sampled.waveform);
        }
    }

    /**
     * Turns a sample the way the view shows it and works out what was asked of it.
     *
     * @param zebraMask filled with the zebra mask, or null for none
     * @param falseColor filled with the false-colour bands, or null for none
     */
    @WorkerThread
    @NonNull
    private static Sampled work(@NonNull Scratch scratch, @NonNull Bitmap sample,
            @NonNull Matrix toShown, int width, int height, boolean histogram, boolean waveform,
            @Nullable Bitmap zebraMask, int zebraLevel, @Nullable Bitmap falseColor) {
        Bitmap shown = scratch.shown;
        if (shown == null || shown.getWidth() != width || shown.getHeight() != height) {
            shown = scratch.shown = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            scratch.pixels = new int[width * height];
            scratch.marks = new int[width * height];
        }
        shown.eraseColor(0);
        new Canvas(shown).drawBitmap(sample, toShown, scratch.paint);
        int[] pixels = scratch.pixels;
        int[] marks = scratch.marks;
        shown.getPixels(pixels, 0, width, 0, 0, width, height);
        Sampled sampled = new Sampled();
        if (histogram) {
            sampled.histogram = histogram(pixels, width * height);
        }
        if (waveform) {
            sampled.waveform = waveform(pixels, width, height);
        }
        if (zebraMask != null) {
            zebra(pixels, marks, width * height, zebraLevel);
            zebraMask.setPixels(marks, 0, width, 0, 0, width, height);
            sampled.zebraMask = zebraMask;
        }
        if (falseColor != null) {
            falseColor(pixels, marks, width * height);
            falseColor.setPixels(marks, 0, width, 0, 0, width, height);
            sampled.falseColor = falseColor;
        }
        return sampled;
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        Bitmap zebraMask = mZebraMask;
        Bitmap falseColor = mFalseColor;
        Bitmap any = falseColor != null ? falseColor : zebraMask;
        if (any == null) {
            return;
        }
        mDrawMatrix.setScale((float) getWidth() / any.getWidth(),
                (float) getHeight() / any.getHeight());
        if (falseColor != null) {
            canvas.drawBitmap(falseColor, mDrawMatrix, mFalseColorPaint);
        }
        if (zebraMask != null) {
            if (mZebraShader == null || mZebraShaderMask != zebraMask) {
                mZebraShader = zebraShader(zebraMask);
                mZebraShaderMask = zebraMask;
            }
            mZebraPaint.setShader(mZebraShader);
            canvas.drawRect(0, 0, getWidth(), getHeight(), mZebraPaint);
        }
    }

    /**
     * The stripes, kept to where the mask is opaque: diagonal, a stripe's width of colour then a
     * stripe's width of nothing, and sharp-edged however far the mask is scaled up.
     */
    @MainThread
    @NonNull
    private Shader zebraShader(@NonNull Bitmap mask) {
        BitmapShader maskShader = new BitmapShader(
                mask, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        Matrix toView = new Matrix();
        toView.setScale((float) getWidth() / mask.getWidth(),
                (float) getHeight() / mask.getHeight());
        maskShader.setLocalMatrix(toView);
        float period = 2 * mStripeWidth;
        Shader stripes = new LinearGradient(0, 0, period, period,
                new int[] {mZebraColor, mZebraColor, 0, 0}, new float[] {0f, 0.5f, 0.5f, 1f},
                Shader.TileMode.REPEAT);
        return new ComposeShader(maskShader, stripes, PorterDuff.Mode.SRC_IN);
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
            mWorkerThread = new HandlerThread("ExposureTools");
            mWorkerThread.start();
            mWorker = new Handler(mWorkerThread.getLooper());
            mScratch = new Scratch();
        }
        return mWorker;
    }

    @MainThread
    private void stopWorker() {
        if (mWorkerThread != null) {
            // A sample still being worked on finishes and is posted back, where it is dropped.
            // It may still be reading the sample and writing the spares, so the next worker
            // gets bitmaps of its own.
            mWorkerThread.quit();
            mWorkerThread = null;
            mWorker = null;
            mScratch = null;
            mWorkerGeneration++;
            mSample = null;
            mSpareZebraMask = null;
            mSpareFalseColor = null;
        }
        mBusy = false;
    }

    /** What a worker reuses from one sample to the next, and only it touches. */
    private static final class Scratch {
        /** The sample turned as the view shows it. */
        @Nullable
        Bitmap shown;

        /** {@link #shown}'s pixels. */
        @Nullable
        int[] pixels;

        /** The marks made from {@link #pixels}. */
        @Nullable
        int[] marks;

        /** Turns the sample, filtering so a turn at a slant stays smooth. */
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    }

    /** What a finished sample made, each null where it was not asked for. */
    private static final class Sampled {
        /** The histogram, or null when it was not counted. */
        @Nullable
        Histogram histogram;

        /** The waveform, or null when it was not counted. */
        @Nullable
        Waveform waveform;

        /** The zebra mask, or null when zebras were not marked. */
        @Nullable
        Bitmap zebraMask;

        /** The false-colour bands, or null when false colour was not marked. */
        @Nullable
        Bitmap falseColor;
    }

    /** A bitmap to mark into: the spare if it is the right size, otherwise a new one. */
    @NonNull
    private static Bitmap spare(@Nullable Bitmap spare, int width, int height) {
        return spare != null && spare.getWidth() == width && spare.getHeight() == height
                ? spare : Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    }

    /** Greys a preview, or shows it in colour again. Below API 17 it stays in colour. */
    @MainThread
    private void greyPreview(@NonNull TextureView preview, boolean grey) {
        if (Build.VERSION.SDK_INT >= 17) {
            preview.setLayerPaint(grey ? mGreyPaint : null);
        }
    }

    /**
     * How far a view of this size is scaled down to sample it: to about {@link #SAMPLE_PIXELS}
     * pixels, and never up.
     */
    @AnyThread
    @VisibleForTesting
    static float sampleScale(int width, int height) {
        long pixels = (long) width * height;
        if (pixels <= SAMPLE_PIXELS) {
            return 1f;
        }
        return (float) Math.sqrt((double) SAMPLE_PIXELS / pixels);
    }

    /** The luma at and above which zebras show, for a fraction of white. */
    @AnyThread
    @VisibleForTesting
    static int zebraLevel(float threshold) {
        return Math.round(Math.max(0f, Math.min(1f, threshold)) * 255);
    }

    /** A pixel's Rec. 709 luma, from 0 to 255. */
    @AnyThread
    @VisibleForTesting
    static int luma(int argb) {
        return (LUMA_RED * ((argb >> 16) & 0xFF) + LUMA_GREEN * ((argb >> 8) & 0xFF)
                + LUMA_BLUE * (argb & 0xFF)) >> 8;
    }

    /** Whether a sampled pixel is part of the preview rather than outside it. */
    @AnyThread
    private static boolean isCovered(int argb) {
        return (argb >>> 24) >= COVERED_ALPHA;
    }

    /** Counts the first {@code count} pixels into a histogram. */
    @AnyThread
    @VisibleForTesting
    @NonNull
    static Histogram histogram(@NonNull int[] pixels, int count) {
        int[] luma = new int[Histogram.LEVELS];
        int[] red = new int[Histogram.LEVELS];
        int[] green = new int[Histogram.LEVELS];
        int[] blue = new int[Histogram.LEVELS];
        int counted = 0;
        for (int i = 0; i < count; i++) {
            int pixel = pixels[i];
            if (!isCovered(pixel)) {
                continue;
            }
            luma[luma(pixel)]++;
            red[(pixel >> 16) & 0xFF]++;
            green[(pixel >> 8) & 0xFF]++;
            blue[pixel & 0xFF]++;
            counted++;
        }
        return new Histogram(luma, red, green, blue, counted);
    }

    /** Counts pixels laid out in rows of {@code width} into a waveform, column by column. */
    @AnyThread
    @VisibleForTesting
    @NonNull
    static Waveform waveform(@NonNull int[] pixels, int width, int height) {
        int[] counts = new int[width * Waveform.LEVELS];
        for (int y = 0; y < height; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                int pixel = pixels[row + x];
                if (isCovered(pixel)) {
                    counts[x * Waveform.LEVELS + luma(pixel)]++;
                }
            }
        }
        return new Waveform(width, height, counts);
    }

    /** Marks, opaque black, each of the first {@code count} pixels at or above the level. */
    @AnyThread
    @VisibleForTesting
    static void zebra(@NonNull int[] pixels, @NonNull int[] marks, int count, int level) {
        for (int i = 0; i < count; i++) {
            int pixel = pixels[i];
            marks[i] = isCovered(pixel) && luma(pixel) >= level ? 0xFF000000 : 0;
        }
    }

    /** Colours each of the first {@code count} pixels by its band of the false-colour scale. */
    @AnyThread
    @VisibleForTesting
    static void falseColor(@NonNull int[] pixels, @NonNull int[] marks, int count) {
        for (int i = 0; i < count; i++) {
            int pixel = pixels[i];
            marks[i] = isCovered(pixel) ? FALSE_COLORS[luma(pixel)] : 0;
        }
    }

    /** The false-colour band a luma level falls in, or 0 for none. */
    @AnyThread
    @VisibleForTesting
    @ColorInt
    static int falseColorOf(int luma) {
        return FALSE_COLORS[luma];
    }

    /** Builds {@link #FALSE_COLORS}. */
    @NonNull
    private static int[] falseColorScale() {
        int[] scale = new int[256];
        fill(scale, 0, 6, FALSE_COLOR_CRUSHED);
        fill(scale, 7, 10, FALSE_COLOR_SHADOW);
        fill(scale, 97, 107, FALSE_COLOR_GREY);
        fill(scale, 133, 142, FALSE_COLOR_SKIN);
        fill(scale, 248, 252, FALSE_COLOR_BRIGHT);
        fill(scale, 253, 255, FALSE_COLOR_CLIPPED);
        return scale;
    }

    private static void fill(@NonNull int[] scale, int from, int to, @ColorInt int color) {
        for (int level = from; level <= to; level++) {
            scale[level] = color;
        }
    }
}
