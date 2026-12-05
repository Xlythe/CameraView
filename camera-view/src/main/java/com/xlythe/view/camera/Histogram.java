package com.xlythe.view.camera;

import androidx.annotation.AnyThread;
import androidx.annotation.IntRange;
import androidx.annotation.NonNull;

/**
 * How many pixels of the preview sit at each brightness, for luma and for each of red, green and
 * blue, as a camera's histogram shows them.
 *
 * <p>Levels are the 8-bit values the preview is shown with, from 0, black, to 255, white. Luma is
 * the Rec. 709 weighting of the three. The counts are of what the preview shows, sampled at a
 * reduced size, so they add up to {@link #getPixelCount()} rather than to the camera's
 * resolution: read them as proportions.</p>
 *
 * <p>Each histogram is the app's to keep; nothing reuses it.</p>
 *
 * @see CameraView#setOnHistogramListener
 */
@AnyThread
public final class Histogram {
    /** How many levels each channel counts: one per 8-bit value, 0 black to 255 white. */
    public static final int LEVELS = 256;

    /** Pixels per luma level. */
    private final int[] mLuma;

    /** Pixels per red level. */
    private final int[] mRed;

    /** Pixels per green level. */
    private final int[] mGreen;

    /** Pixels per blue level. */
    private final int[] mBlue;

    /** How many pixels were counted, which each channel's levels add up to. */
    private final int mPixelCount;

    /** Takes the four arrays as they are, so the counter must not touch them after. */
    Histogram(@NonNull int[] luma, @NonNull int[] red, @NonNull int[] green,
            @NonNull int[] blue, int pixelCount) {
        mLuma = luma;
        mRed = red;
        mGreen = green;
        mBlue = blue;
        mPixelCount = pixelCount;
    }

    /** How many pixels were counted, which each channel's levels add up to. */
    @IntRange(from = 0)
    public int getPixelCount() {
        return mPixelCount;
    }

    /** How many pixels have this luma, from 0 to {@link #LEVELS} - 1. */
    @IntRange(from = 0)
    public int getLuma(@IntRange(from = 0, to = LEVELS - 1) int level) {
        return mLuma[level];
    }

    /** How many pixels have this much red, from 0 to {@link #LEVELS} - 1. */
    @IntRange(from = 0)
    public int getRed(@IntRange(from = 0, to = LEVELS - 1) int level) {
        return mRed[level];
    }

    /** How many pixels have this much green, from 0 to {@link #LEVELS} - 1. */
    @IntRange(from = 0)
    public int getGreen(@IntRange(from = 0, to = LEVELS - 1) int level) {
        return mGreen[level];
    }

    /** How many pixels have this much blue, from 0 to {@link #LEVELS} - 1. */
    @IntRange(from = 0)
    public int getBlue(@IntRange(from = 0, to = LEVELS - 1) int level) {
        return mBlue[level];
    }
}
