package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ApplicationProvider;

/**
 * Where {@link ImageView} itself puts a picture of a size for each scale type: the oracle every
 * placement in the library is held to. It lays out a real ImageView, under Robolectric the
 * platform's own code, and reads back where its drawable lands.
 */
public final class ImageViewPlacement {
    /** A portrait view, as a phone held upright shows media in. */
    public static final int VIEW_WIDTH = 300;

    /** Its height. */
    public static final int VIEW_HEIGHT = 400;

    private ImageViewPlacement() {}

    /** Where ImageView places a drawable of a size in a view of a size, in view pixels. */
    @NonNull
    public static RectF of(@NonNull ImageView.ScaleType scaleType, int contentWidth,
            int contentHeight, int viewWidth, int viewHeight) {
        ImageView view = new ImageView(ApplicationProvider.getApplicationContext());
        view.setScaleType(scaleType);
        view.setImageDrawable(new Sized(contentWidth, contentHeight));
        view.measure(View.MeasureSpec.makeMeasureSpec(viewWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(viewHeight, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, viewWidth, viewHeight);
        // FIT_XY stretches the drawable's bounds over the view; every other type moves the
        // drawable, at its own size, by the image matrix.
        RectF placed = new RectF(view.getDrawable().getBounds());
        view.getImageMatrix().mapRect(placed);
        return placed;
    }

    /** Fails unless a placement is ImageView's, to within a tolerance in view pixels. */
    public static void assertPlaced(@NonNull String what, @NonNull RectF expected,
            @NonNull RectF actual, float tolerance) {
        String message = what + ": expected " + expected + " but was " + actual;
        assertEquals(message, expected.left, actual.left, tolerance);
        assertEquals(message, expected.top, actual.top, tolerance);
        assertEquals(message, expected.right, actual.right, tolerance);
        assertEquals(message, expected.bottom, actual.bottom, tolerance);
    }

    /** A drawable that has a size and draws nothing. */
    private static final class Sized extends Drawable {
        /** Its width. */
        private final int mWidth;

        /** Its height. */
        private final int mHeight;

        Sized(int width, int height) {
            mWidth = width;
            mHeight = height;
        }

        @Override
        public int getIntrinsicWidth() {
            return mWidth;
        }

        @Override
        public int getIntrinsicHeight() {
            return mHeight;
        }

        @Override
        public void draw(@NonNull Canvas canvas) {}

        @Override
        public void setAlpha(int alpha) {}

        @Override
        public void setColorFilter(@Nullable ColorFilter filter) {}

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
