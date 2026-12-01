package com.xlythe.view.camera.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;

/**
 * The library's one scrim: black at a share of the theme's {@code backgroundDimAmount}, over
 * everything that isn't the subject. It's cut round the subject in one draw where it can be (a
 * path with a hole, or a mask turned inside out) and from a layer only where it must.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@UiThread
public final class Scrim {
    /**
     * How much of the theme's {@code backgroundDimAmount} a scrim takes. A picture being worked
     * on stays readable round its subject.
     */
    private static final float SHARE = 0.8f;
    /** The platform's own dim amount, for a theme that has none. */
    private static final float PLATFORM_DIM = 0.6f;

    /** How dark the scrim is at its fullest, out of 1. */
    private final float mDim;
    /** Draws the scrim. */
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** Cuts holes from a scrim drawn in a layer. */
    private final Paint mHolePaint =
            new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** The hole or holes being cut; reused. */
    private final Path mPath = new Path();

    public Scrim(@NonNull Context context) {
        mDim = SHARE * Palette.themeFloat(context, android.R.attr.backgroundDimAmount,
                PLATFORM_DIM);
        mPaint.setColor(Color.BLACK);
        mHolePaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
    }

    /** How dark the scrim is at its fullest, out of 1. */
    public float dim() {
        return mDim;
    }

    /**
     * Dims a whole rectangle, behind something lifted above it.
     *
     * @param opacity how dark, out of 1, before the scrim's own share
     */
    public void draw(@NonNull Canvas canvas, @NonNull RectF bounds, float opacity) {
        mPaint.setAlpha(alpha(opacity));
        canvas.drawRect(bounds, mPaint);
    }

    /** A path to build the holes in, emptied; pass it back to {@link #drawAroundHoles}. */
    @NonNull
    public Path holes() {
        mPath.rewind();
        return mPath;
    }

    /**
     * Dims a rectangle except inside one closed outline, in one draw.
     *
     * @param points the outline, x then y, in the canvas's pixels
     * @param opacity how dark, out of 1, before the scrim's own share
     */
    public void drawAround(@NonNull Canvas canvas, @NonNull RectF bounds,
            @NonNull float[] points, int count, float opacity) {
        mPath.rewind();
        mPath.setFillType(Path.FillType.EVEN_ODD);
        mPath.addRect(bounds, Path.Direction.CW);
        addPolygon(mPath, points, count);
        mPaint.setAlpha(alpha(opacity));
        // An outline reaching past the rectangle would otherwise dim beyond it.
        canvas.save();
        canvas.clipRect(bounds);
        canvas.drawPath(mPath, mPaint);
        canvas.restore();
    }

    /**
     * Dims a rectangle except inside the holes built in {@link #holes()}, which may overlap,
     * cut from a layer.
     */
    public void drawAroundHoles(@NonNull Canvas canvas, @NonNull RectF bounds, float opacity) {
        int layer = saveLayer(canvas, bounds);
        mPaint.setAlpha(alpha(opacity));
        canvas.drawRect(bounds, mPaint);
        mPath.setFillType(Path.FillType.WINDING);
        canvas.drawPath(mPath, mHolePaint);
        canvas.restoreToCount(layer);
    }

    /**
     * Dims a rectangle except where an alpha mask is opaque, cut from a layer.
     *
     * @param maskToCanvas maps the mask's pixels onto the canvas
     */
    public void drawAroundMask(@NonNull Canvas canvas, @NonNull RectF bounds,
            @NonNull Bitmap mask, @NonNull Matrix maskToCanvas, float opacity) {
        int layer = saveLayer(canvas, bounds);
        mPaint.setAlpha(alpha(opacity));
        canvas.drawRect(bounds, mPaint);
        canvas.drawBitmap(mask, maskToCanvas, mHolePaint);
        canvas.restoreToCount(layer);
    }

    /**
     * Dims where an inside-out mask is opaque: the subject's mask turned inside out, the size of
     * the picture, in one draw.
     *
     * @param maskToCanvas maps the mask's pixels onto the canvas
     */
    public void drawInverse(@NonNull Canvas canvas, @NonNull Bitmap inverse,
            @NonNull Matrix maskToCanvas, float opacity) {
        mPaint.setAlpha(alpha(opacity));
        canvas.save();
        canvas.concat(maskToCanvas);
        canvas.drawBitmap(inverse, 0, 0, mPaint);
        canvas.restore();
    }

    /** Adds a closed polygon to a path. */
    public static void addPolygon(@NonNull Path path, @NonNull float[] points, int count) {
        path.moveTo(points[0], points[1]);
        for (int i = 1; i < count; i++) {
            path.lineTo(points[i * 2], points[i * 2 + 1]);
        }
        path.close();
    }

    private int alpha(float opacity) {
        return Math.round(255 * Math.max(0f, Math.min(1f, opacity)) * mDim);
    }

    @SuppressWarnings("deprecation")
    private static int saveLayer(@NonNull Canvas canvas, @NonNull RectF bounds) {
        if (Build.VERSION.SDK_INT >= 21) {
            return canvas.saveLayer(bounds, null);
        }
        return canvas.saveLayer(bounds, null, Canvas.ALL_SAVE_FLAG);
    }
}
