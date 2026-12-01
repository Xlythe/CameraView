package com.xlythe.view.camera;

import android.os.Handler;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

/**
 * Turns presses of the keys and buttons that work a shutter into what a camera app does with
 * them: a press and release is a picture, and a press held past the long-press timeout starts
 * whatever a hold does, which ends when the key is let go.
 *
 * <p>One key at a time: while one is down, another pressed is ignored, so a volume key held for a
 * recording is not cut short by the other volume key.</p>
 */
@UiThread
final class ShutterKeys {
    /** What the presses come to. */
    interface Actions {
        /** A key was pressed and let go before it counted as held. */
        void onShutter();

        /**
         * A key has been held past the timeout.
         *
         * @return whether a hold began, so that letting go ends it rather than taking a picture
         */
        boolean onHoldStarted();

        /** The key that began a hold was let go, or the hold was called off. */
        void onHoldEnded();
    }

    /** Where the hold timeout is posted. */
    @NonNull private final Handler mHandler;

    /** How long a key is down before it counts as held. */
    private final long mHoldTimeoutMillis;

    /** What the presses come to. */
    @NonNull private final Actions mActions;

    /** The key or button now down, or null when none is. */
    @Nullable private Object mPressed;

    /** Whether the key now down has started a hold. */
    private boolean mHolding;

    /** Starts a hold once the key now down has been held long enough. */
    private final Runnable mHoldTimeout = this::onHoldTimeout;

    ShutterKeys(@NonNull Handler handler, long holdTimeoutMillis, @NonNull Actions actions) {
        mHandler = handler;
        mHoldTimeoutMillis = holdTimeoutMillis;
        mActions = actions;
    }

    /** A key or button went down. {@code source} names it, so its release can be matched. */
    void press(@NonNull Object source) {
        if (mPressed != null) {
            return;
        }
        mPressed = source;
        mHolding = false;
        mHandler.postDelayed(mHoldTimeout, mHoldTimeoutMillis);
    }

    /** A key or button was let go: a picture if it was pressed briefly, the end of a hold if not. */
    void release(@NonNull Object source) {
        if (!source.equals(mPressed)) {
            return;
        }
        mPressed = null;
        mHandler.removeCallbacks(mHoldTimeout);
        if (mHolding) {
            mHolding = false;
            mActions.onHoldEnded();
        } else {
            mActions.onShutter();
        }
    }

    /**
     * Forgets the key down, taking no picture, and ends a hold it began: for a key the system
     * cancelled, or a view that lost focus or its window while one was down.
     */
    void cancel() {
        mHandler.removeCallbacks(mHoldTimeout);
        boolean holding = mHolding;
        mPressed = null;
        mHolding = false;
        if (holding) {
            mActions.onHoldEnded();
        }
    }

    /** Whether a key or button is down. */
    boolean isPressed() {
        return mPressed != null;
    }

    private void onHoldTimeout() {
        if (mPressed != null && !mHolding) {
            mHolding = mActions.onHoldStarted();
        }
    }
}
