package com.xlythe.view.camera.edit;

import android.graphics.Bitmap;
import android.graphics.Rect;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

/**
 * An object picked out of a picture by {@link ObjectSelector}: where it is, as a mask the size of
 * the picture, and the object itself, cut out with everything around it transparent.
 *
 * <p>What to do with it is the app's: fill the hole it leaves, lift it into an
 * {@link OverlayView} as a sticker, or search for it. The mask is what an inpainting model takes,
 * and the cutout, at {@link #getBounds()}, is what goes back over the picture where it came
 * from.</p>
 */
public final class Selection {
    /** One alpha per pixel of the picture, row major, kept for the pixel queries. */
    private final byte[] mAlpha;
    /** The picture's width, and the mask's. */
    private final int mWidth;
    /** The picture's height, and the mask's. */
    private final int mHeight;
    /** Where the object is in the picture, in its pixels. */
    private final Rect mBounds;
    /** {@link #mAlpha} as a bitmap, the picture's size. */
    private final Bitmap mMask;
    /** The object, the size of {@link #mBounds}, transparent around it. */
    private final Bitmap mCutout;
    /**
     * Whether a model found the object, rather than a loop with no object inside cutting out
     * exactly what it enclosed.
     */
    private final boolean mFound;

    Selection(@NonNull byte[] alpha, int width, int height, @NonNull Rect bounds,
            @NonNull Bitmap mask, @NonNull Bitmap cutout, boolean found) {
        mAlpha = alpha;
        mWidth = width;
        mHeight = height;
        mBounds = bounds;
        mMask = mask;
        mCutout = cutout;
        mFound = found;
    }

    /**
     * The object's mask, an {@link Bitmap.Config#ALPHA_8} bitmap the size of the picture: opaque
     * over the object, clear elsewhere, and in between along a soft edge.
     */
    @NonNull
    public Bitmap getMask() {
        return mMask;
    }

    /**
     * The object cut out of the picture, the size of {@link #getBounds()}, with everything around
     * it transparent.
     */
    @NonNull
    public Bitmap getCutout() {
        return mCutout;
    }

    /** Where the object is in the picture, in its pixels; the cutout's place. */
    @NonNull
    public Rect getBounds() {
        return new Rect(mBounds);
    }

    /** The mask's alpha, one byte per pixel of the picture, row major; not a copy. */
    @NonNull
    byte[] alpha() {
        return mAlpha;
    }

    /** The picture's width, and the mask's. */
    int width() {
        return mWidth;
    }

    /** The picture's height, and the mask's. */
    int height() {
        return mHeight;
    }

    /** How much of a pixel of the picture is the object, from 0, not at all, to 255. */
    @VisibleForTesting
    int alphaAt(int x, int y) {
        if (x < 0 || y < 0 || x >= mWidth || y >= mHeight) {
            return 0;
        }
        return mAlpha[y * mWidth + x] & 0xFF;
    }

    /** Whether a model found the object, rather than a loop cutting out what it enclosed. */
    @VisibleForTesting
    boolean isFound() {
        return mFound;
    }
}
