package com.xlythe.sample.camera;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

/**
 * The box a camera app draws around a subject it is following, laid over the CameraView it was
 * tapped on. The library reports where the subject is and draws nothing itself.
 */
public class SubjectBox extends View {
    /** The box's line, white so it reads over most scenes. */
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** How round the box's corners are, in pixels. */
    private final float mCornerRadius;

    /** Where the subject is, in this view's coordinates, or null while nothing is followed. */
    @Nullable
    private RectF mBounds;

    public SubjectBox(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        float density = getResources().getDisplayMetrics().density;
        mPaint.setStyle(Paint.Style.STROKE);
        mPaint.setStrokeWidth(2 * density);
        mPaint.setColor(0xFFFFFFFF);
        mCornerRadius = 8 * density;
    }

    /** Draws the box at the subject's bounds. */
    @UiThread
    public void show(@NonNull RectF bounds) {
        mBounds = new RectF(bounds);
        invalidate();
    }

    /** Takes the box away once the subject is lost. */
    @UiThread
    public void hide() {
        mBounds = null;
        invalidate();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        RectF bounds = mBounds;
        if (bounds != null) {
            canvas.drawRoundRect(bounds, mCornerRadius, mCornerRadius, mPaint);
        }
    }
}
