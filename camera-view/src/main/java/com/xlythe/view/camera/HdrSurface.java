package com.xlythe.view.camera;

import android.graphics.Matrix;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.widget.FrameLayout;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.RequiresApi;
import androidx.core.view.ViewCompat;

import com.xlythe.view.camera.gl.HdrEglSurface;
import com.xlythe.view.camera.gl.HdrRelay;
import com.xlythe.view.camera.gl.HdrYuv;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Shows a stream that carries HDR - a camera preview, a video - as HDR.
 *
 * <p>Streams are normally drawn on a TextureView, which the view hierarchy composites into the
 * window like any other view: a 10-bit HLG or PQ stream drawn there is tone-mapped into the
 * window's range, so it shows as SDR. A SurfaceView hands its buffers to the display compositor
 * as they are, 10 bits and dataspace included, which is the path the platform shows HDR video
 * on. So while an HDR stream plays, it is drawn on a SurfaceView beneath the TextureView, and the
 * TextureView is hidden; when it stops, the TextureView comes back.</p>
 *
 * <p>The view's clip reaches the SurfaceView: the window draws over it everywhere the view's
 * clip leaves out, so rounded corners from an outline, a Compose clip, or a parent's clip show
 * as they do on the TextureView. So does the view's alpha, from Android 10, where a SurfaceView
 * is given the alpha the view and its parents add up to. A rotation or a mirror of the view, or
 * of a parent, does not: the compositor positions a SurfaceView by the rectangle it covers. While
 * the view is turned or mirrored, a stream that says its colour space is drawn onto the surface
 * through GL instead, by an {@link HdrRelay}, turned and mirrored as the view is, from Android 13
 * where the device can. Where it cannot, or the view is faded before Android 10, the surface is
 * not available. {@link Host#onAvailabilityChanged()} says whenever that may have changed, so that
 * a stream moves between the two ways onto the surface, or to the TextureView, tone-mapped, and
 * back. A camera mirrors and turns its own buffers, so a preview needs none of this for
 * itself.</p>
 *
 * <p>The window is held in HDR colour mode, through {@link HdrColorMode}, for as long as the
 * SurfaceView shows a stream: the SurfaceView does not need it, but whatever the window draws
 * beside the stream, such as an Ultra HDR picture, does.</p>
 *
 * <p>A user asks for the surface with {@link #acquire} and holds the {@link Lease} for as long as
 * anything may write into it. Streams can overlap - a camera rebind delivers the new request
 * before it has finished with the old one - so the SurfaceView is only hidden once every lease is
 * released, and only the newest lease positions it.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class HdrSurface {
    /** The first release whose displays say whether they show HDR, and whose windows go HDR. */
    private static final int MIN_SDK = 26;

    /** The first release that gives a SurfaceView's layer the view's alpha. */
    private static final int LAYER_ALPHA_SDK = 29;

    /** How far from zero a matrix entry may be and still count as zero. */
    private static final float EPSILON = 1e-4f;

    /**
     * How long the surface stays after the last stream lets go, for the next one to take it.
     * A camera builds its next session a few frames after closing the last, and switching the
     * window out of HDR and back in between would show.
     */
    private static final long SETTLE_DELAY_MILLIS = 300;

    /** The view the HDR surface stands in for. */
    public interface Host {
        /** The view the stream is drawn on as SDR, or null while there is none. */
        @MainThread
        @Nullable
        View getSdrView();

        /**
         * {@link #isAvailable()} has changed, because the view was turned, mirrored or faded in
         * a way the HDR surface cannot follow, or stopped being. A stream moves to wherever it
         * belongs now.
         */
        @MainThread
        default void onAvailabilityChanged() {}
    }

    /** Hears from the surface on behalf of one stream. */
    public interface Listener {
        /**
         * The surface exists, at the size asked for, and can be written to. Called again with the
         * new surface after {@link #onSurfaceLost()}, once there is one.
         */
        @MainThread
        void onSurfaceReady(@NonNull Surface surface);

        /** The surface was destroyed, as happens when the window is hidden. */
        @MainThread
        void onSurfaceLost();
    }

    /** One stream's claim on the HDR surface. */
    public final class Lease {
        /** Told when the surface is ready, and when it is lost. */
        private final Listener mListener;
        /** The buffer width asked for, or 0 for whatever size the view has. */
        private final int mWidth;
        /** The buffer height asked for, or 0 for whatever size the view has. */
        private final int mHeight;
        /** Whether the listener holds the current surface. */
        private boolean mDelivered;
        /** The stream's colour space, or none where it did not say. */
        @HdrEglSurface.ColorSpace
        private final int mColorSpace;
        /** Whether the stream goes onto the surface through GL, turned as the view is. */
        private final boolean mRelayed;
        /** The relay drawing the stream, while there is one. */
        @Nullable
        private HdrRelay mRelay;
        /** Where the stream's buffer goes in the view, as last set. */
        private final Matrix mTransform = new Matrix();

        private Lease(@NonNull Listener listener, int width, int height,
                @HdrEglSurface.ColorSpace int colorSpace, boolean relayed) {
            mListener = listener;
            mWidth = width;
            mHeight = height;
            mColorSpace = colorSpace;
            mRelayed = relayed;
        }

        /** Whether the stream is drawn through GL rather than written onto the surface. */
        @MainThread
        public boolean isRelayed() {
            return mRelayed;
        }

        /**
         * Positions the stream in the view.
         *
         * <p>Only a scale and a translation reach the screen: they map the buffer, as the
         * SurfaceView stretches it over its own bounds, onto where it belongs. Only the newest
         * stream's transform is applied; an older one that is still closing no longer decides what
         * is on screen.</p>
         */
        @MainThread
        public void setTransform(@NonNull Matrix transform) {
            mTransform.set(transform);
            if (this != mCurrent || mSurfaceView == null) {
                return;
            }
            if (mRelayed) {
                placeRelay(this);
                return;
            }
            float[] values = new float[9];
            transform.getValues(values);
            mSurfaceView.setPivotX(0f);
            mSurfaceView.setPivotY(0f);
            mSurfaceView.setScaleX(values[Matrix.MSCALE_X]);
            mSurfaceView.setScaleY(values[Matrix.MSCALE_Y]);
            mSurfaceView.setTranslationX(values[Matrix.MTRANS_X]);
            mSurfaceView.setTranslationY(values[Matrix.MTRANS_Y]);
        }

        /**
         * Gives the surface up, once nothing writes into it any more or ever will. Safe to call
         * more than once.
         */
        @MainThread
        public void release() {
            if (!mLeases.remove(this)) {
                return;
            }
            releaseRelay(this);
            if (this == mCurrent) {
                mCurrent = null;
            }
            mHandler.removeCallbacks(mSettle);
            mHandler.postDelayed(mSettle, SETTLE_DELAY_MILLIS);
        }
    }

    /** The view the SurfaceView is added to, beneath its other children. */
    private final ViewGroup mHost;
    /** Says which view the SurfaceView stands in for. */
    private final Host mSdrViews;
    /** Posts {@link #mSettle}. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    /** Every lease whose stream may still be writing into the surface. */
    private final Set<Lease> mLeases = new LinkedHashSet<>();
    /** Goes back to the SDR view once no stream holds the surface any more. */
    private final Runnable mSettle = this::settle;
    /** Hands the surface to the newest lease, if it is ready for it. */
    private final Runnable mDeliver = this::deliverIfReady;
    /** Follows the SurfaceView's surface as it is created, resized and destroyed. */
    private final SurfaceHolder.Callback mSurfaceCallback = new SurfaceHolder.Callback() {
        @Override
        public void surfaceCreated(@NonNull SurfaceHolder holder) {}

        @Override
        public void surfaceChanged(
                @NonNull SurfaceHolder holder, int format, int width, int height) {
            mSurfaceWidth = width;
            mSurfaceHeight = height;
            // Posted: showing a hidden SurfaceView creates its surface at once, inside acquire,
            // before the stream asking for it has been handed its lease.
            postDelivery();
        }

        @Override
        public void surfaceDestroyed(@NonNull SurfaceHolder holder) {
            mSurfaceWidth = 0;
            mSurfaceHeight = 0;
            for (Lease lease : mLeases.toArray(new Lease[0])) {
                // A relay stops drawing into the surface before it goes.
                releaseRelay(lease);
                if (lease.mDelivered && mLeases.contains(lease)) {
                    lease.mDelivered = false;
                    lease.mListener.onSurfaceLost();
                }
            }
        }
    };

    /** The HDR surface, created the first time an HDR stream asks for it. */
    @Nullable
    private SurfaceView mSurfaceView;
    /** The newest stream's lease, or null while the newest stream is SDR or there is none. */
    @Nullable
    private Lease mCurrent;
    /** The buffer width the surface was last fixed at, or 0 while it follows the view. */
    private int mFixedWidth;
    /** The buffer height the surface was last fixed at, or 0 while it follows the view. */
    private int mFixedHeight;
    /** The surface's width as last reported, or 0 while there is no surface. */
    private int mSurfaceWidth;
    /** The surface's height as last reported, or 0 while there is no surface. */
    private int mSurfaceHeight;
    /** The window held in HDR colour mode, or null while none is. */
    @Nullable
    private Window mHdrWindow;
    /** Whether a stream has been handed the surface since the SDR view last showed. */
    private boolean mShowing;
    /**
     * Whether a relay failed in this process: no 10-bit window, or a GPU that cannot sample a
     * stream's Y'CbCr. Neither changes, so a turned view's stream goes to the TextureView after.
     */
    private static boolean sRelayFailed;
    /** Whether the view could be followed when last looked at, before each frame. */
    private boolean mFollowable = true;
    /** Looks at the view before each frame, for a change the HDR surface has to follow. */
    private final ViewTreeObserver.OnPreDrawListener mPreDraw = () -> {
        onPreDraw();
        return true;
    };

    /**
     * @param host the view the SurfaceView is added to, beneath its other children
     * @param sdrViews says which of the host's views the SurfaceView stands in for
     */
    public HdrSurface(@NonNull ViewGroup host, @NonNull Host sdrViews) {
        mHost = host;
        mSdrViews = sdrViews;
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            return;
        }
        host.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View view) {
                mFollowable = isFollowable(mHost);
                view.getViewTreeObserver().addOnPreDrawListener(mPreDraw);
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View view) {
                view.getViewTreeObserver().removeOnPreDrawListener(mPreDraw);
            }
        });
        if (ViewCompat.isAttachedToWindow(host)) {
            mFollowable = isFollowable(host);
            host.getViewTreeObserver().addOnPreDrawListener(mPreDraw);
        }
    }

    /**
     * Whether an HDR stream would show as HDR here: a display that shows HDR, in a window that
     * can go HDR.
     *
     * <p>Asked before an HDR stream is sent here at all: on an SDR display it gains nothing, and
     * gives up the view transforms a TextureView keeps.</p>
     */
    @MainThread
    public boolean isAvailable() {
        return isAvailable(HdrEglSurface.NONE);
    }

    /**
     * Whether a stream in a colour space acquired now would be drawn through GL, because the
     * view is turned or mirrored, rather than written straight onto the SurfaceView. A lease
     * that no longer matches this has to be acquired again.
     */
    @MainThread
    public boolean wouldRelay(@HdrEglSurface.ColorSpace int colorSpace) {
        return !isFollowable(mHost) && canRelay(colorSpace);
    }

    /**
     * Whether an HDR stream in a colour space would show as HDR here: as {@link #isAvailable()},
     * or, where the view is turned or mirrored, drawn through GL.
     */
    @MainThread
    public boolean isAvailable(@HdrEglSurface.ColorSpace int colorSpace) {
        if (Build.VERSION.SDK_INT < MIN_SDK || mHost.getWindowToken() == null) {
            return false;
        }
        if (!isFollowable(mHost) && !canRelay(colorSpace)) {
            return false;
        }
        Display display = mHost.getDisplay();
        return display != null && display.isHdr();
    }

    /**
     * Whether a stream in a colour space can be drawn through GL, turned as the view is: Android
     * 13, EGL's colour space, a view faded only from Android 10, and no relay failed before.
     */
    @MainThread
    private boolean canRelay(@HdrEglSurface.ColorSpace int colorSpace) {
        return Build.VERSION.SDK_INT >= HdrYuv.MIN_SDK && colorSpace != HdrEglSurface.NONE
                && !sRelayFailed && isTurnedOnly(mHost) && HdrEglSurface.isSupported(colorSpace);
    }

    /**
     * Whether everything that keeps a view from being followed is a turn, a mirror or a tilt,
     * which a relay can draw: nothing faded where a SurfaceView's layer has no alpha.
     */
    @MainThread
    private static boolean isTurnedOnly(@NonNull View view) {
        if (Build.VERSION.SDK_INT >= LAYER_ALPHA_SDK) {
            return true;
        }
        View at = view;
        while (at != null) {
            if (at.getAlpha() < 1f) {
                return false;
            }
            ViewParent parent = at.getParent();
            at = parent instanceof View ? (View) parent : null;
        }
        return true;
    }

    /** Forgets that a relay failed, for tests. */
    @VisibleForTesting
    static void resetRelayFailure() {
        sRelayFailed = false;
    }

    /**
     * Whether a SurfaceView can follow how a view is shown: neither it nor a parent turned or
     * mirrored, and, before Android 10, none faded.
     */
    @MainThread
    @VisibleForTesting
    static boolean isFollowable(@NonNull View view) {
        View at = view;
        while (at != null) {
            if (!isScaleAndTranslation(at.getMatrix())
                    || (Build.VERSION.SDK_INT < LAYER_ALPHA_SDK && at.getAlpha() < 1f)) {
                return false;
            }
            ViewParent parent = at.getParent();
            at = parent instanceof View ? (View) parent : null;
        }
        return true;
    }

    /** Whether a matrix only scales, by positive amounts, and moves. */
    @VisibleForTesting
    static boolean isScaleAndTranslation(@NonNull Matrix matrix) {
        if (matrix.isIdentity()) {
            return true;
        }
        float[] values = new float[9];
        matrix.getValues(values);
        return Math.abs(values[Matrix.MSKEW_X]) < EPSILON
                && Math.abs(values[Matrix.MSKEW_Y]) < EPSILON
                && values[Matrix.MSCALE_X] > 0f && values[Matrix.MSCALE_Y] > 0f
                && Math.abs(values[Matrix.MPERSP_0]) < EPSILON
                && Math.abs(values[Matrix.MPERSP_1]) < EPSILON;
    }

    /** The alpha a view is shown with: its own times every parent's. */
    @MainThread
    @VisibleForTesting
    static float effectiveAlpha(@NonNull View view) {
        float alpha = 1f;
        View at = view;
        while (at != null) {
            alpha *= at.getAlpha();
            ViewParent parent = at.getParent();
            at = parent instanceof View ? (View) parent : null;
        }
        return alpha;
    }

    /**
     * Before each frame: gives the SurfaceView the alpha the view is shown with, and says when
     * the view stops or starts being something the SurfaceView can follow.
     */
    @MainThread
    private void onPreDraw() {
        SurfaceView surfaceView = mSurfaceView;
        if (surfaceView != null && Build.VERSION.SDK_INT >= LAYER_ALPHA_SDK) {
            float alpha = effectiveAlpha(mHost);
            if (surfaceView.getAlpha() != alpha) {
                surfaceView.setAlpha(alpha);
            }
        }
        Lease current = mCurrent;
        if (current != null && current.mRelay != null) {
            placeRelay(current);
        }
        boolean followable = isFollowable(mHost);
        if (followable != mFollowable) {
            mFollowable = followable;
            mSdrViews.onAvailabilityChanged();
        }
    }

    /**
     * Tells a relay where the stream goes: the corners of its buffer, placed in the view as its
     * transform says, then carried to the window by the view's own turn, mirror and scale, then
     * into the surface's buffer, which the compositor stretches over the rectangle the view
     * covers.
     */
    @MainThread
    private void placeRelay(@NonNull Lease lease) {
        HdrRelay relay = lease.mRelay;
        SurfaceView surfaceView = mSurfaceView;
        if (relay == null || surfaceView == null || mSurfaceWidth <= 0 || mSurfaceHeight <= 0
                || Build.VERSION.SDK_INT < HdrYuv.MIN_SDK) {
            return;
        }
        relay.setCorners(HdrRelay.toClip(relayCorners(mHost, lease.mTransform,
                surfaceView.getWidth(), surfaceView.getHeight(), mSurfaceWidth, mSurfaceHeight),
                mSurfaceWidth, mSurfaceHeight));
    }

    /**
     * Where a stream's buffer corners land in a surface's buffer, in pixels: top left, top right,
     * bottom left, bottom right.
     *
     * @param view the view the stream is shown in, turned or not
     * @param transform where the stream's buffer, stretched over the view, goes in the view
     * @param viewWidth the surface view's width, which the buffer is stretched over
     * @param viewHeight its height
     * @param bufferWidth the surface's buffer width
     * @param bufferHeight its height
     */
    @RequiresApi(29)
    @MainThread
    @VisibleForTesting
    @NonNull
    static float[] relayCorners(@NonNull View view, @NonNull Matrix transform, int viewWidth,
            int viewHeight, int bufferWidth, int bufferHeight) {
        Matrix toWindow = new Matrix();
        view.transformMatrixToGlobal(toWindow);
        // The compositor places a SurfaceView over the rectangle its turned bounds cover.
        RectF covered = new RectF(0, 0, viewWidth, viewHeight);
        toWindow.mapRect(covered);
        float[] corners = {0, 0, viewWidth, 0, 0, viewHeight, viewWidth, viewHeight};
        transform.mapPoints(corners);
        toWindow.mapPoints(corners);
        float scaleX = covered.width() > 0 ? bufferWidth / covered.width() : 0f;
        float scaleY = covered.height() > 0 ? bufferHeight / covered.height() : 0f;
        for (int i = 0; i < 4; i++) {
            corners[2 * i] = (corners[2 * i] - covered.left) * scaleX;
            corners[2 * i + 1] = (corners[2 * i + 1] - covered.top) * scaleY;
        }
        return corners;
    }

    /** Stops a lease's relay, if it has one. */
    @MainThread
    private void releaseRelay(@NonNull Lease lease) {
        HdrRelay relay = lease.mRelay;
        if (relay != null) {
            lease.mRelay = null;
            relay.release();
        }
    }

    /**
     * Moves the stream onto the HDR surface.
     *
     * <p>The listener hears once the surface is that size, at the soonest on the next pass of the
     * main thread. The SDR view is hidden and the window switched to HDR at that point rather
     * than now, so the last SDR frame stays up until there is somewhere for the new stream to
     * go.</p>
     *
     * @param width the buffer width the writer needs, such as a camera's stream size, or 0 for
     *     a writer that scales to whatever size the surface has, such as a video decoder
     * @param height the buffer height, or 0 alongside a width of 0
     */
    @MainThread
    @NonNull
    public Lease acquire(int width, int height, @NonNull Listener listener) {
        return acquire(width, height, HdrEglSurface.NONE, listener);
    }

    /**
     * Moves a stream in a colour space onto the HDR surface: as {@link #acquire(int, int,
     * Listener)}, and where the view is turned or mirrored, through GL. The listener is then
     * handed the relay's surface to write into, which takes any size.
     */
    @MainThread
    @NonNull
    public Lease acquire(int width, int height, @HdrEglSurface.ColorSpace int colorSpace,
            @NonNull Listener listener) {
        mHandler.removeCallbacks(mSettle);
        boolean relayed = !isFollowable(mHost) && canRelay(colorSpace);
        Lease lease = new Lease(listener, width, height, colorSpace, relayed);
        mLeases.add(lease);
        mCurrent = lease;
        SurfaceView surfaceView = ensureSurfaceView();
        surfaceView.setVisibility(View.VISIBLE);
        layOut(surfaceView);
        if (relayed) {
            // The relay draws at the view's size, and the stream writes into the relay.
            width = 0;
            height = 0;
            surfaceView.setScaleX(1f);
            surfaceView.setScaleY(1f);
            surfaceView.setTranslationX(0f);
            surfaceView.setTranslationY(0f);
        }
        if (width != mFixedWidth || height != mFixedHeight) {
            // A camera sizes its stream from the surface, so the surface has to be the stream's
            // size; the view then scales it to the screen. A decoder scales to any size.
            mFixedWidth = width;
            mFixedHeight = height;
            if (width > 0 && height > 0) {
                surfaceView.getHolder().setFixedSize(width, height);
            } else {
                surfaceView.getHolder().setSizeFromLayout();
            }
        }
        // Posted, so that a listener hears about the surface only once it holds its lease.
        postDelivery();
        return lease;
    }

    /**
     * Moves the stream back onto the SDR view, because the newest stream is SDR.
     *
     * <p>The SurfaceView stays until the streams still holding it let go, so nothing is left
     * writing into a destroyed surface.</p>
     */
    @MainThread
    public void showSdr() {
        mCurrent = null;
        showSdrView();
        releaseColorMode();
        if (mLeases.isEmpty()) {
            hideSurfaceView();
        }
    }

    /**
     * Forgets every stream and puts the views and the window back as they were. For a host that
     * has left the window, or a camera that has closed, neither of which is coming back for the
     * streams it had.
     */
    @MainThread
    public void reset() {
        mHandler.removeCallbacks(mSettle);
        for (Lease lease : mLeases) {
            releaseRelay(lease);
        }
        mLeases.clear();
        mCurrent = null;
        showSdrView();
        releaseColorMode();
        hideSurfaceView();
    }

    /** Whether the HDR surface is on screen in place of the SDR view. */
    @MainThread
    public boolean isShowing() {
        return mShowing && mSurfaceView != null && mSurfaceView.getVisibility() == View.VISIBLE;
    }

    /** The HDR surface's view, or null before an HDR stream has asked for one. */
    @VisibleForTesting
    @Nullable
    public SurfaceView getSurfaceView() {
        return mSurfaceView;
    }

    /** Hands the surface to the newest lease on the next pass, if it is ready for it then. */
    @MainThread
    private void postDelivery() {
        mHandler.removeCallbacks(mDeliver);
        mHandler.post(mDeliver);
    }

    @MainThread
    private void deliverIfReady() {
        Lease lease = mCurrent;
        SurfaceView surfaceView = mSurfaceView;
        if (lease == null || lease.mDelivered || surfaceView == null || mSurfaceWidth <= 0
                || mSurfaceHeight <= 0) {
            return;
        }
        if (!lease.mRelayed && lease.mWidth > 0 && (mSurfaceWidth != lease.mWidth
                || mSurfaceHeight != lease.mHeight)) {
            return;
        }
        Surface surface = surfaceView.getHolder().getSurface();
        if (surface == null || !surface.isValid()) {
            return;
        }
        lease.mDelivered = true;
        mShowing = true;
        View sdrView = mSdrViews.getSdrView();
        if (sdrView != null) {
            sdrView.setVisibility(View.INVISIBLE);
        }
        acquireColorMode();
        if (lease.mRelayed && Build.VERSION.SDK_INT >= HdrYuv.MIN_SDK) {
            startRelay(lease, surface);
        } else {
            lease.mListener.onSurfaceReady(surface);
        }
    }

    /** Starts drawing a lease's stream onto the surface through GL. */
    @RequiresApi(HdrYuv.MIN_SDK)
    @MainThread
    private void startRelay(@NonNull Lease lease, @NonNull Surface surface) {
        HdrRelay relay = new HdrRelay(surface, lease.mColorSpace, new HdrRelay.Listener() {
            @Override
            public void onInputSurface(@NonNull Surface input) {
                if (lease.mDelivered && mLeases.contains(lease)) {
                    lease.mListener.onSurfaceReady(input);
                }
            }

            @Override
            public void onFailed() {
                if (lease.mRelay == null) {
                    return;
                }
                sRelayFailed = true;
                releaseRelay(lease);
                mSdrViews.onAvailabilityChanged();
            }
        });
        lease.mRelay = relay;
        relay.setInputSize(lease.mWidth, lease.mHeight);
        placeRelay(lease);
    }

    @MainThread
    private void settle() {
        if (mCurrent == null && mLeases.isEmpty()) {
            showSdr();
        }
    }

    @MainThread
    @NonNull
    private SurfaceView ensureSurfaceView() {
        if (mSurfaceView == null) {
            mSurfaceView = new SurfaceView(mHost.getContext());
            mSurfaceView.getHolder().addCallback(mSurfaceCallback);
            // Beneath the SDR view, which is hidden rather than removed while the stream is HDR:
            // its owner may be holding on to it, as a camera holds on to its preview's texture.
            mHost.addView(mSurfaceView, 0, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        return mSurfaceView;
    }

    /**
     * Lays the SurfaceView out over the host straight away, as the host's next layout would.
     * A host inside Compose's AndroidView is laid out again only when its own size changes, so a
     * SurfaceView added or shown afterwards would otherwise never get a frame, and never a
     * surface.
     */
    @MainThread
    private void layOut(@NonNull SurfaceView surfaceView) {
        if (!ViewCompat.isLaidOut(mHost)) {
            return;
        }
        int width = Math.max(0, mHost.getWidth() - mHost.getPaddingLeft()
                - mHost.getPaddingRight());
        int height = Math.max(0, mHost.getHeight() - mHost.getPaddingTop()
                - mHost.getPaddingBottom());
        surfaceView.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        surfaceView.layout(mHost.getPaddingLeft(), mHost.getPaddingTop(),
                mHost.getPaddingLeft() + width, mHost.getPaddingTop() + height);
    }

    @MainThread
    private void showSdrView() {
        mShowing = false;
        View sdrView = mSdrViews.getSdrView();
        if (sdrView != null) {
            sdrView.setVisibility(View.VISIBLE);
        }
    }

    @MainThread
    private void hideSurfaceView() {
        if (mSurfaceView == null) {
            return;
        }
        // Gone rather than invisible, which releases the surface and the buffers behind it.
        mSurfaceView.setVisibility(View.GONE);
        mSurfaceView.setScaleX(1f);
        mSurfaceView.setScaleY(1f);
        mSurfaceView.setTranslationX(0f);
        mSurfaceView.setTranslationY(0f);
    }

    @MainThread
    private void acquireColorMode() {
        if (mHdrWindow != null) {
            return;
        }
        Window window = HdrColorMode.windowOf(mHost);
        if (window == null) {
            return;
        }
        HdrColorMode.acquire(window);
        mHdrWindow = window;
    }

    @MainThread
    private void releaseColorMode() {
        Window window = mHdrWindow;
        if (window == null) {
            return;
        }
        mHdrWindow = null;
        HdrColorMode.release(window);
    }
}
