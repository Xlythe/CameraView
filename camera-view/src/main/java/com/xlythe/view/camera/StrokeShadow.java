package com.xlythe.view.camera;

import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;

/**
 * A soft dark shadow under stroked lines, so a thin line drawn over a camera preview reads over
 * a bright sky as well as a dark room. Drawn first, then the lines over it.
 *
 * <p>It is a true blur wherever the canvas can blur a stroke: in software, and in hardware from
 * API 28. Before that hardware drawing ignores mask filters, so it stacks rings instead, each a
 * little narrower and adding a little more shadow, finely enough not to show as steps.</p>
 */
final class StrokeShadow {
    /** How many rings stand in for the blur where the canvas can't blur. */
    @VisibleForTesting
    static final int RINGS = 12;

    /** Draws the shadow. */
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Blurs the shadow, where the canvas can. */
    private final BlurMaskFilter mBlur;

    /** How far the shadow reaches beyond each side of a line before it is blurred, in pixels. */
    private final float mSpread;

    /** How far the blur softens it, in pixels. */
    private final float mRadius;

    /** How dark it is where it is darkest, from 0 to 1. */
    private final float mStrength;

    /**
     * @param spread how far the shadow reaches beyond each side of a line before blurring, in
     *     pixels
     * @param radius how far the blur softens it, in pixels
     * @param strength how dark it is where it is darkest, from 0 to 1
     */
    StrokeShadow(float spread, float radius, float strength) {
        mSpread = spread;
        mRadius = radius;
        mStrength = strength;
        mBlur = new BlurMaskFilter(radius, BlurMaskFilter.Blur.NORMAL);
        mPaint.setStyle(Paint.Style.STROKE);
        mPaint.setStrokeCap(Paint.Cap.ROUND);
        mPaint.setStrokeJoin(Paint.Join.ROUND);
        mPaint.setColor(Color.BLACK);
    }

    /** Draws the shadow of a path stroked strokeWidth wide, faded by alpha, from 0 to 1. */
    @UiThread
    void draw(@NonNull Canvas canvas, @NonNull Path path, float strokeWidth, float alpha) {
        if (Build.VERSION.SDK_INT < 28 && canvas.isHardwareAccelerated()) {
            drawRings(canvas, path, strokeWidth, alpha);
            return;
        }
        mPaint.setMaskFilter(mBlur);
        mPaint.setStrokeWidth(strokeWidth + 2 * mSpread);
        mPaint.setAlpha(Math.round(255 * mStrength * alpha));
        canvas.drawPath(path, mPaint);
    }

    /**
     * Stacks rings out to where the blur would fade, each narrower than the last. Where all of
     * them overlap, at the line, they add up to the full strength; further out fewer overlap, so
     * the shadow thins out ring by ring.
     */
    @VisibleForTesting
    @UiThread
    void drawRings(@NonNull Canvas canvas, @NonNull Path path, float strokeWidth, float alpha) {
        mPaint.setMaskFilter(null);
        float reach = mSpread + mRadius;
        float each = 1 - (float) Math.pow(1 - mStrength * alpha, 1.0 / RINGS);
        mPaint.setAlpha(Math.round(255 * each));
        for (int i = 0; i < RINGS; i++) {
            mPaint.setStrokeWidth(strokeWidth + 2 * reach * (RINGS - i) / RINGS);
            canvas.drawPath(path, mPaint);
        }
    }
}
