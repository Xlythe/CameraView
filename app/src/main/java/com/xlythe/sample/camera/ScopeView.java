package com.xlythe.sample.camera;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.Histogram;
import com.xlythe.view.camera.Waveform;

/**
 * The sample's own exposure scope: CameraView hands out the numbers, and this draws them, as a
 * histogram (luma filled, red, green and blue as lines) or as a waveform trace.
 */
public class ScopeView extends View {
    /** How much brighter than its share of the column a waveform level is drawn. */
    private static final int WAVEFORM_GAIN = 6;

    /** Fills the scope's background, so it reads over any scene. */
    private final Paint mBackgroundPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Fills the luma histogram. */
    private final Paint mLumaPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Draws the red, green and blue histograms as lines. */
    private final Paint mChannelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Scales the waveform's trace up to the scope, smoothly. */
    private final Paint mTracePaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    /** The scope's bounds, inset from the view's rounded background. */
    private final RectF mBounds = new RectF();

    /** Reused for each histogram channel. */
    private final Path mPath = new Path();

    /** The histogram shown, or null when a waveform or nothing is. */
    @Nullable
    private Histogram mHistogram;

    /** The waveform's trace, one pixel per column and level, or null when none is shown. */
    @Nullable
    private Bitmap mTrace;

    /** The trace's pixels, reused while the column count stays the same. */
    @Nullable
    private int[] mTracePixels;

    public ScopeView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        mBackgroundPaint.setColor(0x99000000);
        mLumaPaint.setColor(0x99FFFFFF);
        mChannelPaint.setStyle(Paint.Style.STROKE);
        mChannelPaint.setStrokeWidth(context.getResources().getDisplayMetrics().density);
    }

    /** Shows a histogram in place of whatever was shown. */
    @MainThread
    public void showHistogram(@NonNull Histogram histogram) {
        mHistogram = histogram;
        mTrace = null;
        invalidate();
    }

    /** Shows a waveform in place of whatever was shown. */
    @MainThread
    public void showWaveform(@NonNull Waveform waveform) {
        int columns = waveform.getColumnCount();
        int rows = Math.max(1, waveform.getRowCount());
        if (columns == 0) {
            return;
        }
        if (mTrace == null || mTrace.getWidth() != columns) {
            mTrace = Bitmap.createBitmap(columns, Waveform.LEVELS, Bitmap.Config.ARGB_8888);
            mTracePixels = new int[columns * Waveform.LEVELS];
        }
        int[] pixels = mTracePixels;
        for (int column = 0; column < columns; column++) {
            for (int level = 0; level < Waveform.LEVELS; level++) {
                int alpha = Math.min(255,
                        waveform.getCount(column, level) * 255 * WAVEFORM_GAIN / rows);
                // White at the top, as a waveform monitor draws it.
                pixels[(Waveform.LEVELS - 1 - level) * columns + column] =
                        (alpha << 24) | 0x00FFFFFF;
            }
        }
        mTrace.setPixels(pixels, 0, columns, 0, 0, columns, Waveform.LEVELS);
        mHistogram = null;
        invalidate();
    }

    /** Clears the scope. */
    @MainThread
    public void clear() {
        mHistogram = null;
        mTrace = null;
        invalidate();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        float radius = getResources().getDisplayMetrics().density * 8;
        canvas.drawRoundRect(0, 0, getWidth(), getHeight(), radius, radius, mBackgroundPaint);
        float inset = radius / 2;
        mBounds.set(inset, inset, getWidth() - inset, getHeight() - inset);
        if (mTrace != null) {
            canvas.drawBitmap(mTrace, null, mBounds, mTracePaint);
        } else if (mHistogram != null) {
            drawHistogram(canvas, mHistogram);
        }
    }

    private void drawHistogram(@NonNull Canvas canvas, @NonNull Histogram histogram) {
        int tallest = 1;
        for (int level = 0; level < Histogram.LEVELS; level++) {
            tallest = Math.max(tallest, histogram.getLuma(level));
        }
        histogramPath(histogram, 0, tallest, true);
        canvas.drawPath(mPath, mLumaPaint);
        int[] colors = {0xCCFF5252, 0xCC69F0AE, 0xCC448AFF};
        for (int channel = 1; channel <= 3; channel++) {
            histogramPath(histogram, channel, tallest, false);
            mChannelPaint.setColor(colors[channel - 1]);
            canvas.drawPath(mPath, mChannelPaint);
        }
    }

    /** Traces one channel, 0 for luma then red, green and blue, closed below for a fill. */
    private void histogramPath(@NonNull Histogram histogram, int channel, int tallest,
            boolean closed) {
        mPath.reset();
        float step = mBounds.width() / (Histogram.LEVELS - 1);
        for (int level = 0; level < Histogram.LEVELS; level++) {
            int count = channel == 0 ? histogram.getLuma(level)
                    : channel == 1 ? histogram.getRed(level)
                    : channel == 2 ? histogram.getGreen(level)
                    : histogram.getBlue(level);
            float x = mBounds.left + level * step;
            float y = mBounds.bottom - mBounds.height() * Math.min(1f, (float) count / tallest);
            if (level == 0) {
                mPath.moveTo(x, closed ? mBounds.bottom : y);
                if (closed) {
                    mPath.lineTo(x, y);
                }
            } else {
                mPath.lineTo(x, y);
            }
        }
        if (closed) {
            mPath.lineTo(mBounds.right, mBounds.bottom);
            mPath.close();
        }
    }
}
