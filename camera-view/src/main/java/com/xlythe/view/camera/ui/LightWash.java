package com.xlythe.view.camera.ui;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;

/**
 * Light passing through a subject, kept inside it by its mask: a ring spreading from a tap, and
 * one sweep across once it's found. Both are added to the picture, in the palette's wash.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@UiThread
public final class LightWash {
    /** How bright the wash is at its peak, out of 1. */
    private static final float PEAK = 0.55f;
    /** How wide the sweeping band is, against the subject's diagonal. */
    private static final float BAND = 0.45f;
    /** How far off upright the sweeping band leans, in degrees. */
    private static final float LEAN_DEGREES = 28f;

    /** The colours. */
    private final Palette mPalette;
    /** Draws the light through the mask. */
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** Places a gradient; reused. */
    private final Matrix mMatrix = new Matrix();
    /** A ring of light, the shape of a circle of radius 1; set with the palette. */
    private RadialGradient mRing;
    /** A band of light one unit wide, running along x; set with the palette. */
    private LinearGradient mSweep;

    public LightWash(@NonNull Palette palette) {
        mPalette = palette;
        mPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
        paletteChanged();
    }

    /** Picks up a change of the palette's highlight. */
    public void paletteChanged() {
        int light = mPalette.wash();
        int clear = light & 0x00FFFFFF;
        int bright = Palette.withAlpha(light, PEAK);
        mRing = new RadialGradient(0, 0, 1, new int[] {clear, clear, bright, clear},
                new float[] {0f, 0.66f, 0.93f, 1f}, Shader.TileMode.CLAMP);
        mSweep = new LinearGradient(0, 0, 1, 0, new int[] {clear, bright, clear},
                new float[] {0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
    }

    /**
     * A ring of light spreading through the mask. The canvas is in the mask's pixels; the ring is
     * given in the picture's, which the mask is a scaled copy of.
     *
     * @param scaleX pixels of the mask per pixel of the picture, across
     * @param scaleY pixels of the mask per pixel of the picture, down
     */
    public void drawRing(@NonNull Canvas canvas, @NonNull Bitmap mask, float x, float y,
            float radius, float scaleX, float scaleY, float opacity) {
        placeRing(x, y, radius, scaleX, scaleY, opacity);
        canvas.drawBitmap(mask, 0, 0, mPaint);
    }

    /** A ring of light spreading through a shape, all in the canvas's pixels. */
    public void drawRing(@NonNull Canvas canvas, @NonNull Path shape, float x, float y,
            float radius, float opacity) {
        placeRing(x, y, radius, 1f, 1f, opacity);
        canvas.drawPath(shape, mPaint);
    }

    /**
     * One band of light crossing the mask from the top left, leaning a little off upright. The
     * canvas is in the mask's pixels; the subject's bounds are in the picture's.
     *
     * @param progress how far across, from 0 to 1; its strength is a half sine over that span
     * @param minBand the narrowest the band may be, in the picture's pixels
     */
    public void drawSweep(@NonNull Canvas canvas, @NonNull Bitmap mask, @NonNull RectF bounds,
            float progress, float minBand, float scaleX, float scaleY, float opacity) {
        if (progress <= 0f || progress >= 1f) {
            return;
        }
        placeSweep(bounds, progress, minBand, scaleX, scaleY, opacity);
        canvas.drawBitmap(mask, 0, 0, mPaint);
    }

    /** One band of light crossing a shape, all in the canvas's pixels; as the masked sweep. */
    public void drawSweep(@NonNull Canvas canvas, @NonNull Path shape, @NonNull RectF bounds,
            float progress, float minBand, float opacity) {
        if (progress <= 0f || progress >= 1f) {
            return;
        }
        placeSweep(bounds, progress, minBand, 1f, 1f, opacity);
        canvas.drawPath(shape, mPaint);
    }

    /** Readies the paint with the ring, placed in the canvas's pixels. */
    private void placeRing(float x, float y, float radius, float scaleX, float scaleY,
            float opacity) {
        mMatrix.setScale(Math.max(0.5f, radius), Math.max(0.5f, radius));
        mMatrix.postTranslate(x, y);
        mMatrix.postScale(scaleX, scaleY);
        mRing.setLocalMatrix(mMatrix);
        mPaint.setShader(mRing);
        mPaint.setAlpha(Math.round(255 * opacity));
    }

    /** Readies the paint with the sweeping band, placed in the canvas's pixels. */
    private void placeSweep(@NonNull RectF bounds, float progress, float minBand, float scaleX,
            float scaleY, float opacity) {
        float diagonal = (float) Math.hypot(bounds.width(), bounds.height());
        float band = Math.max(diagonal * BAND, minBand);
        float travel = Motion.easeInOut(progress) * (diagonal + band * 2) - band;
        double lean = Math.toRadians(LEAN_DEGREES);
        mMatrix.setScale(band, band);
        mMatrix.postRotate(LEAN_DEGREES);
        mMatrix.postTranslate(bounds.left + travel * (float) Math.cos(lean),
                bounds.top + travel * (float) Math.sin(lean));
        mMatrix.postScale(scaleX, scaleY);
        mSweep.setLocalMatrix(mMatrix);
        mPaint.setShader(mSweep);
        float strength = (float) Math.sin(Math.PI * progress);
        mPaint.setAlpha(Math.round(255 * opacity * strength));
    }
}
