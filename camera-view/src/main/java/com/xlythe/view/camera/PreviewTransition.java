package com.xlythe.view.camera;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Matrix;
import android.os.Build;
import android.os.SystemClock;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.Interpolator;

import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Carries the preview from one camera session's transform to the next, so that starting or
 * stopping a recording does not make it jump.
 *
 * <p>A backend rebuilds its session to record, and the new session may crop its stream to another
 * shape: CameraX, for one, crops every output to what they all share, and a 16:9 recording beside
 * a 4:3 preview narrows it. Applied as it arrives, the new transform snaps the picture to a new
 * zoom. Instead, the change is measured as how far it would move the corners of the view:</p>
 * <ul>
 *   <li>not at all, and nothing happens;</li>
 *   <li>within {@link #HOLD_LIMIT}, and the old transform stays, so what is visible stays where
 *       it was, at the cost of the preview and the recording disagreeing by that much at most;</li>
 *   <li>further, and the transform glides from old to new, over the platform's short animation
 *       time, on whatever frame is showing - the last one of the old session until the new one
 *       delivers.</li>
 * </ul>
 *
 * <p>Nothing moves until the new session's first frame is drawn. Until then the frame on screen is
 * the old session's last, and while the camera reconfigures the window may not draw at all, so a
 * glide begun as the new transform arrives can be over before anyone sees it. The new frame is
 * first drawn where the old one was, and the change is carried out from there, frame by
 * frame.</p>
 *
 * <p>Holding and gliding both draw one buffer with another session's transform, which is only
 * right when the two buffers are the same size, and so cover the same part of the sensor. A new
 * session may hand over a buffer of another size, though. Then the change is measured from what
 * the backend says the new buffer needs to show what was on screen, its {@code equivalent}. A
 * backend that cannot say has the new transform applied with the new buffer's first frame.</p>
 *
 * <p>Two transforms turned differently are not glided between; the new one applies at once, as
 * it always did. So does every transform that does not come from a rebuilt session - a layout
 * change, a rotation, a camera closing - because only the switch was ever asked to change.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class PreviewTransition {
    /** What happens to the preview when a rebuilt session's transform arrives. */
    @IntDef({SAME, HOLD, GLIDE, SNAP})
    @Retention(RetentionPolicy.SOURCE)
    @interface Step {}

    /** The new transform shows what the old one does, so nothing changes. */
    static final int SAME = 0;
    /** Close enough that the old transform stays, and what is visible with it. */
    static final int HOLD = 1;
    /** Too far to hold, so the transform glides from the old to the new. */
    static final int GLIDE = 2;
    /** The two cannot be compared, so the new transform applies at once. */
    static final int SNAP = 3;

    /**
     * How far, as a fraction of the view's half-diagonal, the preview may stay from where the new
     * session would put it. For a zoom about the centre that is the zoom itself, so 5% holds a
     * crop up to 5% wider or narrower than the new one, the most a recording can then differ from
     * what was framed.
     */
    @VisibleForTesting
    static final float HOLD_LIMIT = 0.05f;

    /** Moves smaller than this many pixels are rounding, not a change of crop. */
    @VisibleForTesting
    static final float SAME_LIMIT_PIXELS = 0.5f;

    /**
     * How long an expected transform is waited for. A session that never delivers one - a bind
     * that failed, say - must not leave the next layout change to be mistaken for it, so the
     * expectation lapses; a rebuild slower than this snaps, as every rebuild used to.
     */
    @VisibleForTesting
    static final long EXPECT_WINDOW_MILLIS = 5_000;

    /** The pace of a glide: gentle away from the old crop and into the new. */
    private static final Interpolator EASE = new AccelerateDecelerateInterpolator();

    /** Where a transform is put on screen. */
    interface Display {
        /** Shows the preview through this transform. The matrix may be reused afterwards. */
        @MainThread
        void setTransform(@NonNull Matrix matrix);
    }

    /** Where every transform goes. */
    private final Display mDisplay;

    /** How long a glide lasts, in milliseconds, before the system's animator scale. */
    private final long mGlideMillis;

    /** The transform on screen now. */
    private final Matrix mShown = new Matrix();

    /** The transform the camera last asked for, which differs from the shown one while held. */
    private final Matrix mAsked = new Matrix();

    /** The width of the buffer the asked-for transform was made for; zero before there is one. */
    private int mBufferWidth;

    /** The height of the buffer the asked-for transform was made for; zero before there is one. */
    private int mBufferHeight;

    /**
     * Until when, in {@link SystemClock#uptimeMillis} time, the next preview transform is taken
     * to come from a session rebuilt to record or to stop; zero while none is expected.
     */
    private long mExpectedUntil;

    /** The glide under way, if one is. */
    @Nullable
    private ValueAnimator mGlide;

    /** A transform waiting for the first frame of a buffer of another size, or null. */
    @Nullable
    private Matrix mPending;

    /** What the pending buffer needs to show what is on screen now, or null if not known. */
    @Nullable
    private Matrix mPendingEquivalent;

    /** The width of the pending transform's buffer. */
    private int mPendingBufferWidth;

    /** The height of the pending transform's buffer. */
    private int mPendingBufferHeight;

    /** The width of the view the pending transform was made for. */
    private int mPendingViewWidth;

    /** The height of the view the pending transform was made for. */
    private int mPendingViewHeight;

    PreviewTransition(@NonNull Display display, long glideMillis) {
        mDisplay = display;
        mGlideMillis = glideMillis;
    }

    /**
     * Says that the next preview transform is the one a rebuilt session asks for: the session to
     * record in, or the one after it.
     */
    @MainThread
    void expect() {
        mExpectedUntil = SystemClock.uptimeMillis() + EXPECT_WINDOW_MILLIS;
    }

    /**
     * Shows the preview through a transform made for a buffer of the given size.
     *
     * <p>Only a transform that was {@link #expect expected} is held or glided to. Any other is
     * applied straight away, ending a glide or a hold, except one that repeats the transform
     * already being held or glided to, which changes nothing.</p>
     */
    @MainThread
    void show(@NonNull Matrix asked, int bufferWidth, int bufferHeight,
            int viewWidth, int viewHeight) {
        show(asked, null, bufferWidth, bufferHeight, viewWidth, viewHeight);
    }

    /**
     * Shows the preview through a transform made for a buffer of the given size.
     *
     * @param equivalent the transform that shows, on this buffer, what is on screen now, for a
     *     buffer of another size than the one on screen; null when that cannot be said
     */
    @MainThread
    void show(@NonNull Matrix asked, @Nullable Matrix equivalent, int bufferWidth,
            int bufferHeight, int viewWidth, int viewHeight) {
        boolean expected = mExpectedUntil != 0 && SystemClock.uptimeMillis() <= mExpectedUntil;
        mExpectedUntil = 0;
        if (mPending != null && bufferWidth == mPendingBufferWidth
                && bufferHeight == mPendingBufferHeight) {
            // The new buffer has still to draw a frame: whatever is asked for waits with it.
            mPending.set(asked);
            return;
        }
        mPending = null;
        mPendingEquivalent = null;
        boolean sameBuffer = bufferWidth == mBufferWidth && bufferHeight == mBufferHeight;
        if (!expected) {
            if (sameBuffer && asked.equals(mAsked) && !mShown.equals(mAsked)) {
                // A repeat of the transform being held or glided to.
                return;
            }
            apply(asked, bufferWidth, bufferHeight);
            return;
        }
        if (mBufferWidth <= 0 || mBufferHeight <= 0 || (sameBuffer
                && decide(mShown, mBufferWidth, mBufferHeight, asked, bufferWidth, bufferHeight,
                        viewWidth, viewHeight) == SAME)) {
            // Nothing on screen to carry from, or nothing to carry.
            apply(asked, bufferWidth, bufferHeight);
            return;
        }
        // Until the new session draws, the frame on screen is the old session's last, and while
        // the camera reconfigures the window may not draw at all: a glide begun now would be
        // spent before anyone saw it. So everything waits for the new session's first frame, which
        // is drawn where the old one was - through the transform on screen, if the buffer is the
        // same size, or its equivalent if not - and moves from there.
        cancelGlide();
        mPending = new Matrix(asked);
        if (sameBuffer) {
            mPendingEquivalent = new Matrix(mShown);
        } else {
            mPendingEquivalent = equivalent == null ? null : new Matrix(equivalent);
        }
        mPendingBufferWidth = bufferWidth;
        mPendingBufferHeight = bufferHeight;
        mPendingViewWidth = viewWidth;
        mPendingViewHeight = viewHeight;
    }

    /**
     * Called as the view takes a new frame, before it draws it. A transform set here is drawn
     * with that frame, which is what makes this the moment to change buffers.
     */
    @MainThread
    void onFrameShown() {
        Matrix pending = mPending;
        if (pending == null) {
            return;
        }
        mPending = null;
        Matrix equivalent = mPendingEquivalent;
        mPendingEquivalent = null;
        if (equivalent == null) {
            apply(pending, mPendingBufferWidth, mPendingBufferHeight);
            return;
        }
        // The new frame, showing what the old one did; then on from there as on one buffer.
        apply(equivalent, mPendingBufferWidth, mPendingBufferHeight);
        carryTo(pending, mPendingBufferWidth, mPendingBufferHeight,
                mPendingViewWidth, mPendingViewHeight);
    }

    /** Holds, glides to or applies a rebuilt session's transform, on the buffer on screen. */
    private void carryTo(@NonNull Matrix asked, int bufferWidth, int bufferHeight,
            int viewWidth, int viewHeight) {
        switch (decide(mShown, mBufferWidth, mBufferHeight, asked, bufferWidth, bufferHeight,
                viewWidth, viewHeight)) {
            case SAME:
                apply(asked, bufferWidth, bufferHeight);
                break;
            case HOLD:
                cancelGlide();
                mAsked.set(asked);
                break;
            case GLIDE:
                glideTo(asked);
                break;
            case SNAP:
            default:
                apply(asked, bufferWidth, bufferHeight);
                break;
        }
    }

    /**
     * Puts a transform on screen at once and forgets the buffer, for one that is not a preview's
     * geometry - the identity a closed camera leaves behind, say.
     */
    @MainThread
    void set(@NonNull Matrix matrix) {
        mExpectedUntil = 0;
        mPending = null;
        mPendingEquivalent = null;
        apply(matrix, 0, 0);
    }

    /** Whether a glide is under way, for tests. */
    @VisibleForTesting
    boolean isGliding() {
        return mGlide != null;
    }

    /** Whether the preview is being held away from the transform last asked for, for tests. */
    @VisibleForTesting
    boolean isHeld() {
        return mGlide == null && !mShown.equals(mAsked);
    }

    /** Whether a transform is waiting for its buffer's first frame, for tests. */
    @VisibleForTesting
    boolean isWaitingForFrame() {
        return mPending != null;
    }

    private void apply(@NonNull Matrix matrix, int bufferWidth, int bufferHeight) {
        cancelGlide();
        mAsked.set(matrix);
        mShown.set(matrix);
        mBufferWidth = bufferWidth;
        mBufferHeight = bufferHeight;
        mDisplay.setTransform(mShown);
    }

    private void glideTo(@NonNull Matrix target) {
        cancelGlide();
        long duration = scaledGlideMillis();
        if (duration <= 0) {
            // Animations are off, so the preview goes straight there.
            apply(target, mBufferWidth, mBufferHeight);
            return;
        }
        mAsked.set(target);
        float[] from = new float[9];
        float[] to = new float[9];
        float[] between = new float[9];
        mShown.getValues(from);
        target.getValues(to);
        long startedAt = SystemClock.uptimeMillis();
        // The animator is only the frame clock: where the glide is comes from the time since it
        // began, so a frame that comes late puts the preview where it should be by then.
        ValueAnimator glide = ValueAnimator.ofFloat(0f, 1f);
        glide.setDuration(duration);
        glide.addUpdateListener(animation -> {
            if (mGlide != animation) {
                return;
            }
            float elapsed = (SystemClock.uptimeMillis() - startedAt) / (float) duration;
            if (elapsed >= 1f) {
                finishGlide(animation, to);
                return;
            }
            interpolate(from, to, EASE.getInterpolation(Math.max(elapsed, 0f)), between);
            mShown.setValues(between);
            mDisplay.setTransform(mShown);
        });
        glide.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mGlide != animation) {
                    // Cancelled, by a transform that took the screen or by the glide finishing.
                    return;
                }
                if (SystemClock.uptimeMillis() - startedAt >= duration) {
                    finishGlide(animation, to);
                } else {
                    // The clock ran out before the glide did, as one whose first frame came late
                    // does: it runs again until the glide's time is up.
                    animation.start();
                }
            }
        });
        mGlide = glide;
        glide.start();
    }

    /** Ends a glide exactly on its target, rather than wherever its last frame left it. */
    private void finishGlide(@NonNull Animator glide, @NonNull float[] target) {
        if (mGlide != glide) {
            return;
        }
        mGlide = null;
        glide.cancel();
        mShown.setValues(target);
        mDisplay.setTransform(mShown);
    }

    /** How long a glide lasts at the system's animator duration scale. */
    private long scaledGlideMillis() {
        float scale = 1f;
        if (Build.VERSION.SDK_INT >= 33) {
            scale = ValueAnimator.getDurationScale();
        } else if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) {
            // Before API 33 only whether animations are off can be asked, not how slow they run.
            scale = 0f;
        }
        return (long) (mGlideMillis * scale);
    }

    private void cancelGlide() {
        ValueAnimator glide = mGlide;
        mGlide = null;
        if (glide != null) {
            glide.cancel();
        }
    }

    /**
     * Decides what a rebuilt session's transform does to the preview.
     *
     * @param from the transform on screen
     * @param fromWidth the width of the buffer it was made for, or zero if none was
     * @param to the transform the new session asks for
     */
    @Step
    @VisibleForTesting
    static int decide(@NonNull Matrix from, int fromWidth, int fromHeight,
            @NonNull Matrix to, int toWidth, int toHeight, int viewWidth, int viewHeight) {
        if (viewWidth <= 0 || viewHeight <= 0 || fromWidth <= 0 || fromHeight <= 0
                || fromWidth != toWidth || fromHeight != toHeight) {
            return SNAP;
        }
        float moved = displacement(from, to, viewWidth, viewHeight);
        if (moved <= SAME_LIMIT_PIXELS) {
            return SAME;
        }
        if (!sameOrientation(from, to)) {
            return SNAP;
        }
        float halfDiagonal = (float) Math.hypot(viewWidth, viewHeight) / 2f;
        return moved <= HOLD_LIMIT * halfDiagonal ? HOLD : GLIDE;
    }

    /**
     * How far, in pixels, swapping one transform for the other moves the furthest-moving point of
     * the view: what is drawn at a point under {@code from} is drawn at {@code to} times
     * {@code from}'s inverse of it under {@code to}. Both are affine, so the furthest point is a
     * corner.
     *
     * @return the distance, or infinity when {@code from} cannot be inverted
     */
    @VisibleForTesting
    static float displacement(@NonNull Matrix from, @NonNull Matrix to,
            int viewWidth, int viewHeight) {
        Matrix change = new Matrix();
        if (!from.invert(change)) {
            return Float.POSITIVE_INFINITY;
        }
        change.postConcat(to);
        float[] corners = {0, 0, viewWidth, 0, 0, viewHeight, viewWidth, viewHeight};
        float[] moved = corners.clone();
        change.mapPoints(moved);
        float furthest = 0f;
        for (int i = 0; i < corners.length; i += 2) {
            furthest = Math.max(furthest,
                    (float) Math.hypot(moved[i] - corners[i], moved[i + 1] - corners[i + 1]));
        }
        return furthest;
    }

    /**
     * Whether two transforms turn and mirror the buffer the same way, differing only in how far
     * each axis is stretched and where it sits. Only then is every matrix between them, taken
     * value by value, a plain zoom and shift on the way from one to the other; between two
     * rotations it would pass through a squashed picture.
     */
    @VisibleForTesting
    static boolean sameOrientation(@NonNull Matrix from, @NonNull Matrix to) {
        float[] a = new float[9];
        float[] b = new float[9];
        from.getValues(a);
        to.getValues(b);
        // The linear parts, [[a, b], [c, d]], and from's inverse applied to to's.
        float determinant = a[Matrix.MSCALE_X] * a[Matrix.MSCALE_Y]
                - a[Matrix.MSKEW_X] * a[Matrix.MSKEW_Y];
        if (determinant == 0f || a[Matrix.MPERSP_0] != 0f || a[Matrix.MPERSP_1] != 0f
                || b[Matrix.MPERSP_0] != 0f || b[Matrix.MPERSP_1] != 0f) {
            return false;
        }
        float inverseA = a[Matrix.MSCALE_Y] / determinant;
        float inverseB = -a[Matrix.MSKEW_X] / determinant;
        float inverseC = -a[Matrix.MSKEW_Y] / determinant;
        float inverseD = a[Matrix.MSCALE_X] / determinant;
        float scaleX = inverseA * b[Matrix.MSCALE_X] + inverseB * b[Matrix.MSKEW_Y];
        float skewX = inverseA * b[Matrix.MSKEW_X] + inverseB * b[Matrix.MSCALE_Y];
        float skewY = inverseC * b[Matrix.MSCALE_X] + inverseD * b[Matrix.MSKEW_Y];
        float scaleY = inverseC * b[Matrix.MSKEW_X] + inverseD * b[Matrix.MSCALE_Y];
        float tolerance = 1e-3f * (Math.abs(scaleX) + Math.abs(scaleY));
        return scaleX > 0f && scaleY > 0f
                && Math.abs(skewX) <= tolerance && Math.abs(skewY) <= tolerance;
    }

    /** The matrix a fraction of the way from one to another, value by value. */
    @VisibleForTesting
    static void interpolate(@NonNull float[] from, @NonNull float[] to, float fraction,
            @NonNull float[] into) {
        for (int i = 0; i < into.length; i++) {
            into[i] = from[i] + (to[i] - from[i]) * fraction;
        }
    }
}
