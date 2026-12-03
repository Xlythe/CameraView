package com.xlythe.view.camera;

import android.view.MotionEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

/**
 * Picks out the gestures {@link CameraView} reports from the touches on its preview: a swipe up
 * or down, and a double tap.
 *
 * <p>It sees the same events as tap-to-focus and pinch-to-zoom, and claims none of them for
 * itself, so a gesture that is turned off leaves those exactly as they were. A tap is a touch that
 * stays within the touch slop and lets go before the long-press timeout, which is also what
 * {@link CameraView} counts as a tap; a touch with a second finger in it is a pinch, and is
 * neither a tap nor a swipe.</p>
 */
@UiThread
final class PreviewGestures {
    /**
     * How much steeper than it is wide a swipe has to be, so a diagonal drag is not taken for one.
     * Twice keeps it within about 27 degrees of vertical.
     */
    private static final float SWIPE_STEEPNESS = 2f;

    /**
     * The shortest swipe, as a fraction of the view's height, so the distance scales with a
     * preview that fills a tablet as well as one in a corner of a phone.
     */
    private static final float SWIPE_FRACTION_OF_HEIGHT = 0.1f;

    /** The shortest swipe in touch slops, for a view too small for the fraction to mean much. */
    private static final int SWIPE_MIN_SLOPS = 3;

    /** How far a finger may wander before a touch stops being a tap, in pixels. */
    private final int mTouchSlop;
    /** How far apart, in pixels, the two taps of a double tap may land. */
    private final int mDoubleTapSlop;
    /** How long after the first tap lets go the second may come down, in milliseconds. */
    private final long mDoubleTapTimeoutMillis;
    /** How long a touch may stay down and still be a tap, in milliseconds. */
    private final long mLongPressTimeoutMillis;

    /** Where the touch under way came down, in view coordinates. */
    private float mDownX;
    /** Where the touch under way came down, in view coordinates. */
    private float mDownY;
    /** When the touch under way came down, in {@link MotionEvent#getEventTime()} terms. */
    private long mDownTimeMillis;
    /**
     * When the touch under way first strayed past the touch slop, or -1 while it has not. A touch
     * that strays only after the long-press timeout was a long press first, and is not a swipe.
     */
    private long mStrayedAtMillis = -1;
    /** Whether a second finger joined the touch under way, making it a pinch. */
    private boolean mMultiTouch;
    /** Whether the touch under way came down soon and close enough after a tap to be its second. */
    private boolean mSecondTap;
    /** Whether a tap has ended that the next touch could make a double tap of. */
    private boolean mHasFirstTap;
    /** Where that tap came down, in view coordinates. */
    private float mFirstTapX;
    /** Where that tap came down, in view coordinates. */
    private float mFirstTapY;
    /** When that tap let go, in {@link MotionEvent#getEventTime()} terms. */
    private long mFirstTapUpMillis;

    PreviewGestures(int touchSlop, int doubleTapSlop, long doubleTapTimeoutMillis,
            long longPressTimeoutMillis) {
        mTouchSlop = touchSlop;
        mDoubleTapSlop = doubleTapSlop;
        mDoubleTapTimeoutMillis = doubleTapTimeoutMillis;
        mLongPressTimeoutMillis = longPressTimeoutMillis;
    }

    /**
     * Follows one touch event.
     *
     * @param viewHeight the preview's height, which sets how far a swipe has to go
     * @param swipeEnabled whether to report {@link CameraView.Gesture#SWIPE_VERTICAL}
     * @param doubleTapEnabled whether to report {@link CameraView.Gesture#DOUBLE_TAP}
     * @return the gesture this event completed, or null for none
     */
    @Nullable
    CameraView.Gesture onTouchEvent(@NonNull MotionEvent event, int viewHeight,
            boolean swipeEnabled, boolean doubleTapEnabled) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownX = event.getX();
                mDownY = event.getY();
                mDownTimeMillis = event.getEventTime();
                mStrayedAtMillis = -1;
                mMultiTouch = false;
                mSecondTap = mHasFirstTap
                        && mDownTimeMillis - mFirstTapUpMillis <= mDoubleTapTimeoutMillis
                        && Math.hypot(mDownX - mFirstTapX, mDownY - mFirstTapY) <= mDoubleTapSlop;
                return null;
            case MotionEvent.ACTION_POINTER_DOWN:
                mMultiTouch = true;
                mHasFirstTap = false;
                return null;
            case MotionEvent.ACTION_MOVE:
                if (mStrayedAtMillis < 0 && strayed(event)) {
                    mStrayedAtMillis = event.getEventTime();
                }
                return null;
            case MotionEvent.ACTION_CANCEL:
                mHasFirstTap = false;
                mSecondTap = false;
                return null;
            case MotionEvent.ACTION_UP:
                return onUp(event, viewHeight, swipeEnabled, doubleTapEnabled);
            default:
                return null;
        }
    }

    @Nullable
    private CameraView.Gesture onUp(MotionEvent event, int viewHeight, boolean swipeEnabled,
            boolean doubleTapEnabled) {
        boolean secondTap = mSecondTap;
        mSecondTap = false;
        mHasFirstTap = false;
        if (mMultiTouch) {
            return null;
        }
        if (mStrayedAtMillis < 0 && strayed(event)) {
            mStrayedAtMillis = event.getEventTime();
        }
        if (mStrayedAtMillis < 0) {
            if (event.getEventTime() - mDownTimeMillis >= mLongPressTimeoutMillis) {
                return null;
            }
            if (secondTap && doubleTapEnabled) {
                return CameraView.Gesture.DOUBLE_TAP;
            }
            mHasFirstTap = true;
            mFirstTapX = mDownX;
            mFirstTapY = mDownY;
            mFirstTapUpMillis = event.getEventTime();
            return null;
        }
        if (!swipeEnabled || mStrayedAtMillis - mDownTimeMillis >= mLongPressTimeoutMillis) {
            return null;
        }
        float dx = Math.abs(event.getX() - mDownX);
        float dy = Math.abs(event.getY() - mDownY);
        float shortest = Math.max(SWIPE_MIN_SLOPS * mTouchSlop,
                SWIPE_FRACTION_OF_HEIGHT * viewHeight);
        if (dy >= shortest && dy >= SWIPE_STEEPNESS * dx) {
            return CameraView.Gesture.SWIPE_VERTICAL;
        }
        return null;
    }

    /** Whether the touch under way has wandered past the touch slop at this event. */
    private boolean strayed(MotionEvent event) {
        return Math.hypot(event.getX() - mDownX, event.getY() - mDownY) > mTouchSlop;
    }
}
