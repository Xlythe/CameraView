package com.xlythe.view.camera;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.View;
import android.view.Window;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Shows the HDR streams a view draws on its TextureView - a camera preview, a video - as HDR.
 *
 * <p>From Android 14, HWUI draws a TextureView's buffer in the buffer's own dataspace, so a
 * 10-bit HLG or PQ stream shows as HDR in a window in HDR colour mode. This says whether one
 * would here, and holds the window in that mode, through {@link HdrColorMode}, while one plays.
 * The stream never leaves the TextureView, so the view keeps every transform, fade and clip, and
 * still draws into a copy of its window, as it always has.</p>
 *
 * <p>Before Android 14 a TextureView tone-maps such a stream into the window's range, so it shows
 * as SDR there, and nothing here changes the window.</p>
 *
 * <p>A stream takes a {@link Hold} when it starts and releases it once it has ended. Streams can
 * overlap - a camera rebind delivers its new stream before it has finished with the old one - so
 * the window only goes back once every hold has been released for a moment: a camera builds its
 * next session a few frames after closing the last, and switching the window out of HDR and back
 * in between would show.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class HdrStreams {
    /** The first release whose TextureView shows an HDR stream as HDR. */
    public static final int MIN_SDK = 34;

    /** How long the window stays in HDR after the last stream lets go, for the next one. */
    private static final long SETTLE_DELAY_MILLIS = 300;

    /** One stream's hold on the window's HDR colour mode. */
    public final class Hold {
        private Hold() {}

        /** Lets go, once the stream has ended. Safe to call more than once. */
        @MainThread
        public void release() {
            if (!mHolds.remove(this) || !mHolds.isEmpty()) {
                return;
            }
            mHandler.removeCallbacks(mSettle);
            mHandler.postDelayed(mSettle, SETTLE_DELAY_MILLIS);
        }
    }

    /** The view whose TextureView the streams are drawn on. */
    private final View mView;
    /** Posts {@link #mSettle}. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    /** Every stream still playing. */
    private final Set<Hold> mHolds = new LinkedHashSet<>();
    /** Puts the window back once no stream holds it any more. */
    private final Runnable mSettle = this::settle;
    /** The window held in HDR colour mode, or null while none is. */
    @Nullable
    private Window mHdrWindow;

    /** @param view the view whose TextureView the streams are drawn on */
    public HdrStreams(@NonNull View view) {
        mView = view;
    }

    /**
     * Whether an HDR stream drawn on the view's TextureView would show as HDR: Android 14 or
     * later, in a window, on a display that shows HDR.
     *
     * <p>Asked before a stream is made HDR only for the display's sake, as a camera preview is:
     * on an SDR display a 10-bit stream gains nothing, and limits what else the camera can stream
     * beside it.</p>
     */
    @MainThread
    public boolean isAvailable() {
        if (Build.VERSION.SDK_INT < MIN_SDK || mView.getWindowToken() == null) {
            return false;
        }
        Display display = mView.getDisplay();
        return display != null && display.isHdr();
    }

    /**
     * An HDR stream starts on the TextureView: the window goes into HDR colour mode, where that
     * shows the stream as HDR, and stays there until the hold is released.
     */
    @MainThread
    @NonNull
    public Hold hold() {
        Hold hold = new Hold();
        mHandler.removeCallbacks(mSettle);
        mHolds.add(hold);
        if (mHdrWindow == null && isAvailable()) {
            Window window = HdrColorMode.windowOf(mView);
            if (window != null) {
                HdrColorMode.acquire(window);
                mHdrWindow = window;
            }
        }
        return hold;
    }

    /**
     * Forgets every stream and puts the window back at once. For a view that has left the window,
     * or a camera that has closed, neither of which is coming back for the streams it had.
     */
    @MainThread
    public void reset() {
        mHandler.removeCallbacks(mSettle);
        mHolds.clear();
        releaseWindow();
    }

    /** Whether the window is held in HDR colour mode for a stream. */
    @MainThread
    public boolean isShowing() {
        return mHdrWindow != null;
    }

    @MainThread
    private void settle() {
        if (mHolds.isEmpty()) {
            releaseWindow();
        }
    }

    @MainThread
    private void releaseWindow() {
        Window window = mHdrWindow;
        if (window == null) {
            return;
        }
        mHdrWindow = null;
        HdrColorMode.release(window);
    }
}
