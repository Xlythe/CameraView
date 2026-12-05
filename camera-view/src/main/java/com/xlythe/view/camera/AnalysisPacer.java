package com.xlythe.view.camera;

import androidx.annotation.AnyThread;
import androidx.annotation.VisibleForTesting;

/**
 * Says when the next frame is worth analyzing, so analysis while a shot is framed costs the
 * camera little.
 *
 * <p>Frames are analyzed at most five times a second, and each analysis may take a fifth of the
 * time until the next, so analysis never takes more than a fifth of the time: a phone whose
 * analysis slows down, because it is busy or warm, analyzes less often rather than taking more
 * of it. A phone that reads a frame in 40 to 100 ms analyzes two to five a second; a device
 * slower than that, less often, down to one frame every two seconds. While the camera is capturing,
 * nothing is analyzed: a capture takes a hold as it starts and gives it back as it ends, and a
 * hold not given back runs out on its own. One more interval passes after the last hold before
 * the next analysis, while the camera saves what it captured.</p>
 *
 * <p>Times are in milliseconds on one monotonic clock, passed in, so that a test can turn it.
 * </p>
 */
final class AnalysisPacer {
    /** The shortest wait between two analyses, for five a second. */
    @VisibleForTesting
    static final long MIN_INTERVAL_MILLIS = 200;

    /** The longest wait between two analyses, however slow they are. */
    @VisibleForTesting
    static final long MAX_INTERVAL_MILLIS = 2000;

    /** How many times its own length an analysis waits before the next. */
    @VisibleForTesting
    static final int INTERVALS_PER_ANALYSIS = 5;

    /** How long a capture's hold lasts if it is never given back. */
    static final long MAX_HOLD_MILLIS = 5000;

    /** The wait between one analysis and the next, from how long the last one took. */
    private long mIntervalMillis = MIN_INTERVAL_MILLIS;

    /** When the last analysis started, or none yet. */
    private long mLastStartMillis;

    /** Whether an analysis has started since this pacer was made. */
    private boolean mStarted;

    /** How many captures hold analysis off now. */
    private int mHolds;

    /** When the holds run out if they are not given back. */
    private long mHoldDeadlineMillis;

    /** When the last hold was given back, after which analysis waits one interval more. */
    private long mReleasedMillis;

    /** Whether a hold has been given back since this pacer was made. */
    private boolean mReleased;

    /**
     * Whether a frame arriving now should be analyzed. A true answer counts as that analysis
     * starting, so the caller analyzes the frame and calls {@link #onAnalyzed}.
     */
    @AnyThread
    synchronized boolean shouldAnalyze(long nowMillis) {
        if (mHolds > 0) {
            if (nowMillis < mHoldDeadlineMillis) {
                return false;
            }
            mHolds = 0;
            mReleased = true;
            mReleasedMillis = mHoldDeadlineMillis;
        }
        if (mReleased && nowMillis - mReleasedMillis < mIntervalMillis) {
            // The camera is busy for a moment after a capture, saving it or rebuilding its session.
            return false;
        }
        if (mStarted && nowMillis - mLastStartMillis < mIntervalMillis) {
            return false;
        }
        mStarted = true;
        mLastStartMillis = nowMillis;
        return true;
    }

    /**
     * Whether a capture holds analysis off now, so that the slow part of a frame's analysis
     * not yet begun, such as a read of text, waits for the next frame after it.
     */
    @AnyThread
    synchronized boolean isHeld(long nowMillis) {
        return mHolds > 0 && nowMillis < mHoldDeadlineMillis;
    }

    /** Notes how long the analysis {@link #shouldAnalyze} let start took, to pace the next. */
    @AnyThread
    synchronized void onAnalyzed(long startMillis, long endMillis) {
        long took = Math.max(0, endMillis - startMillis);
        mIntervalMillis = Math.max(MIN_INTERVAL_MILLIS,
                Math.min(MAX_INTERVAL_MILLIS, took * INTERVALS_PER_ANALYSIS));
    }

    /**
     * Holds analysis off while a capture runs, until {@link #release}, or until this long has
     * passed. A hold taken while another is held pushes the time they run out to the later.
     */
    @AnyThread
    synchronized void hold(long nowMillis, long maxMillis) {
        long deadline = nowMillis + maxMillis;
        mHoldDeadlineMillis = mHolds == 0 ? deadline : Math.max(mHoldDeadlineMillis, deadline);
        mHolds++;
    }

    /** Gives back a hold {@link #hold} took. */
    @AnyThread
    synchronized void release(long nowMillis) {
        if (mHolds == 0) {
            return;
        }
        mHolds--;
        if (mHolds == 0) {
            mReleased = true;
            mReleasedMillis = nowMillis;
        }
    }

    /** The wait between analyses now, from how long the last one took. */
    @VisibleForTesting
    synchronized long getIntervalMillis() {
        return mIntervalMillis;
    }
}
