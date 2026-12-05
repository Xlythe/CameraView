package com.xlythe.view.camera;

import androidx.annotation.AnyThread;
import androidx.annotation.IntRange;
import androidx.annotation.NonNull;

/**
 * The preview's luma column by column, as a waveform monitor shows it: for each column, left to
 * right as the preview is shown, how many of its pixels sit at each level.
 *
 * <p>Levels are the 8-bit luma (Rec. 709) the preview is shown with, from 0, black, to 255,
 * white. Columns are of the preview as sampled at a reduced size, so there are fewer of them than
 * the view has pixels across, and each counts at most {@link #getRowCount()} pixels. Drawn with
 * a column's count as its brightness at the height of its level, it is the trace a pro monitor
 * draws.</p>
 *
 * <p>Each waveform is the app's to keep; nothing reuses it.</p>
 *
 * @see CameraView#setOnWaveformListener
 */
@AnyThread
public final class Waveform {
    /** How many levels each column counts: one per 8-bit value, 0 black to 255 white. */
    public static final int LEVELS = 256;

    /** How many columns there are. */
    private final int mColumnCount;

    /** How many rows were sampled, the most any column can count. */
    private final int mRowCount;

    /** Pixels per level, {@link #LEVELS} per column, column after column. */
    private final int[] mCounts;

    /** Takes the counts as they are, so the counter must not touch them after. */
    Waveform(int columnCount, int rowCount, @NonNull int[] counts) {
        mColumnCount = columnCount;
        mRowCount = rowCount;
        mCounts = counts;
    }

    /** How many columns there are, left to right as the preview is shown. */
    @IntRange(from = 0)
    public int getColumnCount() {
        return mColumnCount;
    }

    /** How many rows were sampled: the most pixels any one column counts. */
    @IntRange(from = 0)
    public int getRowCount() {
        return mRowCount;
    }

    /**
     * How many pixels of a column, from 0 to {@link #getColumnCount()} - 1, have this luma, from
     * 0 to {@link #LEVELS} - 1.
     */
    @IntRange(from = 0)
    public int getCount(@IntRange(from = 0) int column,
            @IntRange(from = 0, to = LEVELS - 1) int level) {
        if (column < 0 || column >= mColumnCount) {
            throw new IndexOutOfBoundsException(
                    "Column " + column + " of " + mColumnCount);
        }
        return mCounts[column * LEVELS + level];
    }
}
