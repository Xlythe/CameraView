package com.xlythe.view.camera.viewer;

import android.graphics.Bitmap;
import android.graphics.Rect;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

/**
 * A picture already decoded, answering for its pieces from memory: for one that has to stay as
 * it was decoded, such as an HDR picture a JPEG copy would flatten.
 */
final class BitmapRegionSource implements RegionSource {
    /** The picture, or null once closed. */
    @Nullable
    private Bitmap mBitmap;

    /** Its width, kept after it is closed. */
    private final int mWidth;

    /** Its height. */
    private final int mHeight;

    BitmapRegionSource(@NonNull Bitmap bitmap) {
        mBitmap = bitmap;
        mWidth = bitmap.getWidth();
        mHeight = bitmap.getHeight();
    }

    @AnyThread
    @Override
    public int getWidth() {
        return mWidth;
    }

    @AnyThread
    @Override
    public int getHeight() {
        return mHeight;
    }

    @WorkerThread
    @Nullable
    @Override
    public Bitmap decode(@NonNull Rect region, int sampleSize) {
        Bitmap bitmap;
        synchronized (this) {
            bitmap = mBitmap;
            if (bitmap == null) {
                return null;
            }
            Rect inside = new Rect(region);
            if (!inside.intersect(0, 0, mWidth, mHeight)) {
                return null;
            }
            // A piece is the caller's to recycle, so it is never the picture itself, which
            // createBitmap can return for the whole of an immutable one.
            Bitmap piece = inside.width() == mWidth && inside.height() == mHeight
                    ? bitmap.copy(bitmap.getConfig(), false)
                    : Bitmap.createBitmap(bitmap, inside.left, inside.top, inside.width(),
                            inside.height());
            if (piece == null) {
                return null;
            }
            if (sampleSize <= 1) {
                return piece;
            }
            Bitmap scaled = Bitmap.createScaledBitmap(piece,
                    Math.max(1, inside.width() / sampleSize),
                    Math.max(1, inside.height() / sampleSize), true);
            if (scaled != piece) {
                piece.recycle();
            }
            return scaled;
        }
    }

    @AnyThread
    @Override
    public synchronized void close() {
        if (mBitmap != null) {
            mBitmap.recycle();
            mBitmap = null;
        }
    }
}
