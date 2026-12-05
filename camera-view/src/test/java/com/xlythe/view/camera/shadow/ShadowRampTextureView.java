package com.xlythe.view.camera.shadow;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.view.TextureView;

import androidx.annotation.NonNull;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * A preview that shows a grey ramp: black at the texture's left edge, white at its right, the same
 * down every column.
 *
 * <p>Off a device a TextureView has no layer to copy, so {@code getBitmap} leaves the bitmap as it
 * was. This one fills it as a camera streaming a ramp chart would, in the texture's own
 * coordinates, so anything that turns the sample the way the view shows it can be checked against
 * the ramp it should find.</p>
 */
@Implements(TextureView.class)
public class ShadowRampTextureView extends ShadowAvailableTextureView {
    /** How many times the preview was sampled. */
    private static int sSamples;

    /** Forgets the samples counted, for a test of its own. */
    public static void reset() {
        sSamples = 0;
    }

    /** How many times the preview was sampled since the last reset. */
    public static int samples() {
        return sSamples;
    }

    /**
     * Draws nothing: off a device there is no layer to draw, and newer platforms throw trying to
     * make one for a TextureView in a window.
     */
    @Implementation
    protected void draw(Canvas canvas) {
    }

    @Implementation
    @NonNull
    protected Bitmap getBitmap(@NonNull Bitmap bitmap) {
        sSamples++;
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int[] row = new int[width];
        for (int x = 0; x < width; x++) {
            int level = width == 1 ? 0 : Math.round(x * 255f / (width - 1));
            row[x] = Color.rgb(level, level, level);
        }
        for (int y = 0; y < height; y++) {
            bitmap.setPixels(row, 0, width, 0, y, width, 1);
        }
        return bitmap;
    }
}
