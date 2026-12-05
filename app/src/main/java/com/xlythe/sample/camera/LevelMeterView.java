package com.xlythe.sample.camera;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The sample's own level meter: CameraView reports the sound's peak and RMS in dBFS while it
 * records, and this draws them as a bar for the RMS and a tick for the peak, from -60 dBFS up.
 */
public class LevelMeterView extends View {
    /** The quietest level the meter shows; anything below reads as empty. */
    private static final float FLOOR_DBFS = -60f;

    /** Within this many dB of full scale, the meter turns red. */
    private static final float HOT_DBFS = -3f;

    /** Fills the meter's background. */
    private final Paint mTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Draws the RMS bar. */
    private final Paint mLevelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Draws the peak tick. */
    private final Paint mPeakPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** The last peak heard, in dBFS. */
    private float mPeak = Float.NEGATIVE_INFINITY;

    /** The last RMS heard, in dBFS. */
    private float mRms = Float.NEGATIVE_INFINITY;

    public LevelMeterView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        mTrackPaint.setColor(0x66000000);
        mLevelPaint.setColor(0xFF69F0AE);
        mPeakPaint.setColor(0xFFFFFFFF);
    }

    /** Shows a level reading. */
    @MainThread
    public void show(float peakDbfs, float rmsDbfs) {
        mPeak = peakDbfs;
        mRms = rmsDbfs;
        invalidate();
    }

    /** Empties the meter. */
    @MainThread
    public void clear() {
        show(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY);
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        float radius = getHeight() / 2f;
        canvas.drawRoundRect(0, 0, getWidth(), getHeight(), radius, radius, mTrackPaint);
        mLevelPaint.setColor(mPeak >= HOT_DBFS ? 0xFFFF5252 : 0xFF69F0AE);
        canvas.drawRoundRect(0, 0, getWidth() * fraction(mRms), getHeight(), radius, radius,
                mLevelPaint);
        float peak = getWidth() * fraction(mPeak);
        canvas.drawRect(Math.max(0, peak - radius / 2), 0, peak, getHeight(), mPeakPaint);
    }

    /** How far along the meter a level sits, from the floor to full scale. */
    private static float fraction(float dbfs) {
        if (Float.isInfinite(dbfs) || dbfs <= FLOOR_DBFS) {
            return 0f;
        }
        return Math.min(1f, (dbfs - FLOOR_DBFS) / -FLOOR_DBFS);
    }
}
