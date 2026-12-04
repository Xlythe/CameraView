package com.xlythe.view.camera;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.TypedValue;
import android.view.View;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Px;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;

import com.xlythe.view.camera.ui.Motion;

/**
 * The rule-of-thirds grid {@link CameraView} draws over its preview: two lines each way that
 * split the part of the preview the user sees into nine equal parts.
 *
 * <p>The lines are the theme's {@code colorControlNormal} unless the layout says otherwise, each
 * over a faint dark line a little wider, so they read on a bright scene as well as a dark one.
 * They are chrome rather than something found, so in the library's visual language they stay
 * plain hairlines with no light of their own, and fade in and out with the language's fade rather
 * than blinking on and off.</p>
 */
final class PreviewGrid extends View {
    /** How wide the lines are when nothing says, in dp. */
    static final float DEFAULT_LINE_DP = 1f;

    /** How much wider than the line its shadow is, each side, in dp. */
    private static final float SHADOW_SPREAD_DP = 0.75f;

    /** Under each line, so it shows against a bright scene. */
    @ColorInt
    private static final int SHADOW_COLOR = 0x40000000;

    /** The line colour when the theme has no colorControlNormal. */
    @ColorInt
    static final int FALLBACK_COLOR = 0xB3FFFFFF;

    /** Draws the lines. */
    private final Paint mLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Hides the grid once it has faded out, unless the fade was cut short to show it again. */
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
                setVisibility(GONE);
            }
        }
    };

    /** Draws the shadow under each line. */
    private final Paint mShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** The part of the view the preview shows in, which the grid divides; empty for all of it. */
    private final RectF mArea = new RectF();

    /** What the grid divides this frame: the area, or the whole view. Reused to draw. */
    private final RectF mDrawn = new RectF();

    /** Where the lines are this frame. Reused to draw. */
    private final float[] mLines = new float[4];

    /** How far the shadow spreads either side of the line, in pixels. */
    private final float mShadowSpread;

    PreviewGrid(@NonNull Context context) {
        super(context);
        mShadowSpread = dp(SHADOW_SPREAD_DP);
        mLinePaint.setStyle(Paint.Style.STROKE);
        mShadowPaint.setStyle(Paint.Style.STROKE);
        mShadowPaint.setColor(SHADOW_COLOR);
        setLineColor(themeColor(context, android.R.attr.colorControlNormal, FALLBACK_COLOR));
        setLineWidth(dp(DEFAULT_LINE_DP));
    }

    /**
     * Shows or hides the grid, fading it with the language's fade. The system's animator duration
     * scale sets its pace, so with animations off it is shown or gone at once.
     */
    @UiThread
    void setShown(boolean shown) {
        animate().cancel();
        if (shown) {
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

    /** Sets the lines' colour. */
    @UiThread
    void setLineColor(@ColorInt int color) {
        mLinePaint.setColor(color);
        invalidate();
    }

    @ColorInt
    int getLineColor() {
        return mLinePaint.getColor();
    }

    /** Sets the lines' width. */
    @UiThread
    void setLineWidth(@Px float width) {
        mLinePaint.setStrokeWidth(width);
        mShadowPaint.setStrokeWidth(width + 2 * mShadowSpread);
        invalidate();
    }

    @Px
    float getLineWidth() {
        return mLinePaint.getStrokeWidth();
    }

    /**
     * Sets where the preview shows in this view. The grid divides that, rather than the whole
     * view, so it lines up with what the user sees.
     */
    @UiThread
    void setArea(float left, float top, float right, float bottom) {
        mArea.set(left, top, right, bottom);
        invalidate();
    }

    /**
     * Where the lines are: the two that divide it across, then the two that divide it down, in
     * view pixels.
     */
    @VisibleForTesting
    float[] getLines() {
        RectF area = area();
        mLines[0] = area.left + area.width() / 3f;
        mLines[1] = area.left + area.width() * 2f / 3f;
        mLines[2] = area.top + area.height() / 3f;
        mLines[3] = area.top + area.height() * 2f / 3f;
        return mLines;
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        RectF area = area();
        if (area.isEmpty()) {
            return;
        }
        float[] lines = getLines();
        drawLines(canvas, area, lines, mShadowPaint);
        drawLines(canvas, area, lines, mLinePaint);
    }

    private static void drawLines(@NonNull Canvas canvas, @NonNull RectF area,
            @NonNull float[] lines, @NonNull Paint paint) {
        canvas.drawLine(lines[0], area.top, lines[0], area.bottom, paint);
        canvas.drawLine(lines[1], area.top, lines[1], area.bottom, paint);
        canvas.drawLine(area.left, lines[2], area.right, lines[2], paint);
        canvas.drawLine(area.left, lines[3], area.right, lines[3], paint);
    }

    /** The area set, or the whole view before one is. */
    @NonNull
    private RectF area() {
        if (mArea.isEmpty()) {
            mDrawn.set(0, 0, getWidth(), getHeight());
        } else {
            mDrawn.set(mArea);
        }
        return mDrawn;
    }

    private float dp(float dp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp,
                getResources().getDisplayMetrics());
    }

    /** A colour from the theme, or the fallback if the theme has none. */
    @ColorInt
    static int themeColor(@NonNull Context context, int attribute, @ColorInt int fallback) {
        TypedArray array = context.obtainStyledAttributes(new int[] {attribute});
        try {
            return array.getColor(0, fallback);
        } catch (RuntimeException notAColor) {
            return fallback;
        } finally {
            array.recycle();
        }
    }
}
