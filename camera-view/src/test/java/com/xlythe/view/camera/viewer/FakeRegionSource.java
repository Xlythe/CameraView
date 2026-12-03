package com.xlythe.view.camera.viewer;

import android.graphics.Bitmap;
import android.graphics.Rect;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * A picture of any size that decodes into solid bitmaps, and counts every pixel it hands out
 * that has not been recycled. That count, not the viewer's own bookkeeping, is what a memory
 * test holds the viewer to.
 *
 * <p>It lets go of a bitmap as soon as it sees it recycled, at the next decode or count:
 * Robolectric's legacy bitmaps keep their pixels on the Java heap until nothing reaches them,
 * recycled or not, so a fake that held every bitmap it ever handed out would run the test JVM
 * out of memory over a long test. One the viewer lets go of without recycling stays held, and
 * counted as live, so a test that compares what is live with what the viewer holds catches
 * it.</p>
 */
final class FakeRegionSource implements RegionSource {
    /** One decode, as asked for. */
    static final class Decode {
        /** The stored pixels asked for. */
        final Rect region;

        /** The sample size asked for. */
        final int sampleSize;

        Decode(Rect region, int sampleSize) {
            this.region = region;
            this.sampleSize = sampleSize;
        }
    }

    /** The picture's width. */
    private final int mWidth;

    /** Its height. */
    private final int mHeight;

    /** The colour each decode is filled with. */
    private final int mColor;

    /** Every bitmap handed out and not yet seen recycled. */
    private final List<Bitmap> mHandedOut = new ArrayList<>();

    /** Every decode, in order: what was asked for, never the bitmap. */
    private final List<Decode> mDecodes = new ArrayList<>();

    /** The most pixels handed out and not yet recycled at once. */
    private long mPeakLivePixels;

    /** Whether decodes fail from now on. */
    private boolean mFailing;

    /** Whether the source has been closed. */
    private boolean mClosed;

    FakeRegionSource(int width, int height, int color) {
        mWidth = width;
        mHeight = height;
        mColor = color;
    }

    @Override
    public int getWidth() {
        return mWidth;
    }

    @Override
    public int getHeight() {
        return mHeight;
    }

    @Nullable
    @Override
    public synchronized Bitmap decode(@NonNull Rect region, int sampleSize) {
        mDecodes.add(new Decode(new Rect(region), sampleSize));
        if (mFailing || mClosed) {
            return null;
        }
        Bitmap bitmap = Bitmap.createBitmap(Tiles.ceilDivide(region.width(), sampleSize),
                Tiles.ceilDivide(region.height(), sampleSize), Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(mColor);
        mHandedOut.add(bitmap);
        mPeakLivePixels = Math.max(mPeakLivePixels, livePixels());
        return bitmap;
    }

    @Override
    public synchronized void close() {
        mClosed = true;
    }

    synchronized boolean isClosed() {
        return mClosed;
    }

    synchronized void setFailing(boolean failing) {
        mFailing = failing;
    }

    /** Pixels handed out and not recycled. Forgets the bitmaps that have been. */
    synchronized long livePixels() {
        long pixels = 0;
        Iterator<Bitmap> handedOut = mHandedOut.iterator();
        while (handedOut.hasNext()) {
            Bitmap bitmap = handedOut.next();
            if (bitmap.isRecycled()) {
                handedOut.remove();
            } else {
                pixels += (long) bitmap.getWidth() * bitmap.getHeight();
            }
        }
        return pixels;
    }

    synchronized long peakLivePixels() {
        // A recycle between decodes can only lower the count, so the peak is seen at a decode.
        return Math.max(mPeakLivePixels, livePixels());
    }

    synchronized int decodeCount() {
        return mDecodes.size();
    }

    synchronized List<Decode> decodes() {
        return new ArrayList<>(mDecodes);
    }
}
