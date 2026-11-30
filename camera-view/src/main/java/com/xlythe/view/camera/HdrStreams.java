package com.xlythe.view.camera;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.core.view.ViewCompat;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Shows the HDR streams a view draws on its TextureView - a camera preview, a video - as HDR.
 *
 * <p>From Android 14, HWUI draws a TextureView's buffer in the buffer's own dataspace, so a
 * 10-bit HLG or PQ stream shows as HDR in a window in HDR colour mode. This says whether one
 * would here, and holds the window in that mode, through {@link HdrColorMode}, while one plays.
 * The stream never leaves the TextureView, so the view keeps every transform and clip, and still
 * draws into a copy of its window, as it always has.</p>
 *
 * <p>Before Android 14 a TextureView tone-maps such a stream into the window's range, so it shows
 * as SDR there, and nothing here changes the window.</p>
 *
 * <p>A window in HDR colour mode blends what is faded differently: over a saturated colour the
 * result is not what it was, and in a translucent window a faded view comes out opaque. So while
 * the view or a parent is faded, or its window is translucent, the window is left in the mode it
 * had, and the stream shows tone-mapped, exactly as it did before HDR. That is looked at before
 * each frame. A fade from Compose's graphicsLayer never reaches the View tree, so it cannot be
 * seen here.</p>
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
    /** Looks before each frame for a fade or a translucent window, which HDR would change. */
    private final ViewTreeObserver.OnPreDrawListener mPreDraw = () -> {
        update();
        return true;
    };
    /** The window held in HDR colour mode, or null while none is. */
    @Nullable
    private Window mHdrWindow;
    /** Told when the window goes into HDR colour mode for the streams, or comes out. */
    @Nullable
    private Runnable mShowingListener;
    /**
     * Whether the view's window is translucent or floating by its theme, read when the view
     * attaches, since reading a theme each frame would cost too much.
     */
    private boolean mTranslucentTheme;

    /** @param view the view whose TextureView the streams are drawn on */
    public HdrStreams(@NonNull View view) {
        mView = view;
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            return;
        }
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
                mTranslucentTheme = isTranslucentTheme(v.getRootView().getContext());
                v.getViewTreeObserver().addOnPreDrawListener(mPreDraw);
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                v.getViewTreeObserver().removeOnPreDrawListener(mPreDraw);
            }
        });
        if (ViewCompat.isAttachedToWindow(view)) {
            mTranslucentTheme = isTranslucentTheme(view.getRootView().getContext());
            view.getViewTreeObserver().addOnPreDrawListener(mPreDraw);
        }
    }

    /**
     * Whether an HDR stream drawn on the view's TextureView would show as HDR: Android 14 or
     * later, in a window, on a display that shows HDR.
     *
     * <p>Asked before a stream is made HDR only for the display's sake, as a camera preview is:
     * on an SDR display a 10-bit stream gains nothing, and limits what else the camera can stream
     * beside it. A fade or a translucent window, which come and go, are left out: while one
     * applies the stream shows tone-mapped.</p>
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
     * shows the stream as HDR and changes nothing else, and stays there until the hold is
     * released.
     */
    @MainThread
    @NonNull
    public Hold hold() {
        Hold hold = new Hold();
        mHandler.removeCallbacks(mSettle);
        mHolds.add(hold);
        update();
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

    /**
     * Hears when {@link #isShowing()} changes: a fade or a translucent window came or went, or
     * the streams did. For a stream that can be drawn either way, such as one drawn through GL.
     */
    @MainThread
    public void setOnShowingChangedListener(@Nullable Runnable listener) {
        mShowingListener = listener;
    }

    /**
     * Holds the window in HDR while a stream plays and HDR changes nothing else, and lets go of it
     * while the view is faded or the window translucent.
     */
    @MainThread
    private void update() {
        if (Build.VERSION.SDK_INT < MIN_SDK || mHolds.isEmpty()) {
            // Gone once the last stream has settled.
            return;
        }
        boolean wanted = isAvailable() && effectiveAlpha(mView) >= 1f
                && !isTranslucentWindow(mView, mTranslucentTheme);
        if (wanted && mHdrWindow == null) {
            Window window = HdrColorMode.windowOf(mView);
            if (window != null) {
                HdrColorMode.acquire(window);
                mHdrWindow = window;
                notifyShowingChanged();
            }
        } else if (!wanted) {
            releaseWindow();
        }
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
        notifyShowingChanged();
    }

    @MainThread
    private void notifyShowingChanged() {
        Runnable listener = mShowingListener;
        if (listener != null) {
            listener.run();
        }
    }

    /**
     * The alpha a view is shown with: its own times every parent's, a transition's fade
     * included.
     */
    @VisibleForTesting
    @RequiresApi(29)
    static float effectiveAlpha(@NonNull View view) {
        float alpha = 1f;
        View at = view;
        while (at != null) {
            alpha *= at.getAlpha() * at.getTransitionAlpha();
            ViewParent parent = at.getParent();
            at = parent instanceof View ? (View) parent : null;
        }
        return alpha;
    }

    /** Whether a theme makes its window translucent, or floating, as a dialog's is. */
    private static boolean isTranslucentTheme(@NonNull Context context) {
        TypedArray attributes = context.obtainStyledAttributes(new int[] {
                android.R.attr.windowIsTranslucent, android.R.attr.windowIsFloating});
        try {
            return attributes.getBoolean(0, false) || attributes.getBoolean(1, false);
        } finally {
            attributes.recycle();
        }
    }

    /**
     * Whether the view's window lets what is behind it show through: translucent by its theme or
     * by its pixel format.
     *
     * @param translucentTheme whether the window's theme makes it translucent or floating
     */
    @VisibleForTesting
    static boolean isTranslucentWindow(@NonNull View view, boolean translucentTheme) {
        if (translucentTheme) {
            return true;
        }
        ViewGroup.LayoutParams params = view.getRootView().getLayoutParams();
        if (!(params instanceof WindowManager.LayoutParams)) {
            return false;
        }
        int format = ((WindowManager.LayoutParams) params).format;
        return format == PixelFormat.TRANSLUCENT || format == PixelFormat.TRANSPARENT;
    }
}
