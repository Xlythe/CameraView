package com.xlythe.view.camera;

/**
 * Decides, frame by frame, when a palm has been held up long enough to report, and when it has
 * been down long enough for the next one to be reported.
 *
 * <p>A model misses a hand now and then as it turns, so a palm counts as held through a gap
 * shorter than {@link #GAP_MILLIS}, and as still up, once reported, until it has been gone for
 * {@link #RELEASE_MILLIS}.</p>
 */
final class PalmTrigger {
    /** How long a palm is held up before it counts, so a wave does not. */
    static final long HOLD_MILLIS = 500;
    /** How long a reported palm has to be gone before another can be reported. */
    static final long RELEASE_MILLIS = 500;
    /** The longest a palm being held may go unseen and still count as held. */
    static final long GAP_MILLIS = 200;

    /** When the palm being held was first seen, or -1 while none is. */
    private long mHeldSince = -1;
    /** When a palm was last seen, or -1 before any. */
    private long mLastSeen = -1;
    /** Whether the palm last reported may still be up, so no other is reported yet. */
    private boolean mReported;

    /**
     * Takes one frame's answer.
     *
     * @param palm whether an open palm is in the frame
     * @param timeMillis when the frame was taken, rising from frame to frame
     * @return whether to report a palm now
     */
    boolean onFrame(boolean palm, long timeMillis) {
        long unseen = mLastSeen < 0 ? Long.MAX_VALUE : timeMillis - mLastSeen;
        if (mReported && unseen > RELEASE_MILLIS) {
            mReported = false;
            mHeldSince = -1;
        }
        if (!mReported && mHeldSince >= 0 && unseen > GAP_MILLIS) {
            mHeldSince = -1;
        }
        if (!palm) {
            return false;
        }
        mLastSeen = timeMillis;
        if (mReported) {
            return false;
        }
        if (mHeldSince < 0) {
            mHeldSince = timeMillis;
        }
        if (timeMillis - mHeldSince >= HOLD_MILLIS) {
            mReported = true;
            return true;
        }
        return false;
    }
}
