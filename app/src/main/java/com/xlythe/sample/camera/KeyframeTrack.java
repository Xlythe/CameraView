package com.xlythe.sample.camera;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The video editor's marks for the chosen sticker's keyframes: a small diamond along the
 * playhead's track at each, filled where the playhead is on one. It lies over the playhead's
 * slider and takes no touches, so the slider beneath works through it.
 */
public class KeyframeTrack extends View {
    /** How far a diamond reaches from its middle, in dp. */
    private static final float DIAMOND_DP = 5f;

    /** The keyframes' moments, in milliseconds from the video's start. */
    @NonNull private long[] mTimesMs = new long[0];
    /** How long the video lasts, in milliseconds. */
    private long mDurationMs = 1;
    /** Where the playhead is, in milliseconds. */
    private long mPlayheadMs;
    /** How far in from each side the slider's track starts, in pixels. */
    private int mTrackPadding;
    /** Fills a diamond under the playhead. */
    private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Outlines every diamond. */
    private final Paint mStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** A diamond, rebuilt for each. */
    private final Path mDiamond = new Path();

    public KeyframeTrack(@NonNull Context context) {
        this(context, null);
    }

    public KeyframeTrack(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        TypedArray theme = context.obtainStyledAttributes(
                new int[] {android.R.attr.colorControlActivated});
        int color = theme.getColor(0, 0xFF1E88E5);
        theme.recycle();
        mFill.setColor(color);
        mStroke.setColor(color);
        mStroke.setStyle(Paint.Style.STROKE);
        mStroke.setStrokeWidth(dp(1.5f));
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /**
     * Marks keyframes along a track.
     *
     * @param timesMs the keyframes' moments, in milliseconds from the video's start
     * @param durationMs how long the video lasts
     * @param playheadMs where the playhead is
     * @param trackPadding how far in from each side the slider's track starts, in pixels
     */
    @MainThread
    public void setKeyframes(@NonNull long[] timesMs, long durationMs, long playheadMs,
            int trackPadding) {
        mTimesMs = timesMs;
        mDurationMs = Math.max(1, durationMs);
        mPlayheadMs = playheadMs;
        mTrackPadding = trackPadding;
        invalidate();
    }

    /**
     * Takes no height of its own, so it is as tall as the slider it lies over: a frame that
     * wraps them both is sized by the slider, then gives this the same height.
     */
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int height = MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
                ? MeasureSpec.getSize(heightMeasureSpec) : 0;
        setMeasuredDimension(getDefaultSize(getSuggestedMinimumWidth(), widthMeasureSpec),
                height);
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        float size = dp(DIAMOND_DP);
        float width = getWidth() - 2f * mTrackPadding;
        float y = getHeight() / 2f;
        for (long time : mTimesMs) {
            float x = mTrackPadding + width * Math.min(1f, time / (float) mDurationMs);
            mDiamond.rewind();
            mDiamond.moveTo(x, y - size);
            mDiamond.lineTo(x + size, y);
            mDiamond.lineTo(x, y + size);
            mDiamond.lineTo(x - size, y);
            mDiamond.close();
            if (time == mPlayheadMs) {
                canvas.drawPath(mDiamond, mFill);
            }
            canvas.drawPath(mDiamond, mStroke);
        }
    }

    private float dp(float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics());
    }
}
