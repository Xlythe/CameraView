package com.xlythe.view.camera;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.view.animation.AnimationUtils;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.core.view.ViewCompat;

import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.LightLine;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.ui.Palette;

/**
 * The reticle {@link CameraView} draws where a focus request lands.
 *
 * <p>Driven by what the camera reports, not by the touch: it appears when the camera takes a
 * request and turns to the locked colour only if the camera says it converged.</p>
 *
 * <p>Drawn in the library's visual language, kept quiet because it comes with every tap: its
 * stroke is light with a faint glow in its own colour, just past its edge, over a soft shade. It
 * closes on the point on the shared spring, a lock brightens briefly with one tick, and it lets go
 * by opening part way back out as it fades. With the system's animations off, each state shows at
 * once.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public class FocusReticle extends View {
    /** How long a locked reticle stays up, so the confirmation is readable. */
    private static final long HOLD_MILLIS = 450;

    /** The share of closing in over which the reticle fades in. */
    private static final float FADE_IN = 0.25f;

    /** How wide the bloom of a lock is in time, either side of it, in milliseconds. */
    private static final float LOCK_BLOOM_MILLIS = 170f;

    /**
     * How wide the glow round the stroke is before it is blurred: just past the stroke, so it
     * softens the edge rather than lighting the scene round it.
     */
    private static final float GLOW_DP = 3f;

    /** How opaque the glow is: a confirmation, not a light. */
    private static final float GLOW_ALPHA = 0.25f;

    /** How much brighter the glow is at a lock. */
    private static final float LOCK_GLOW = 0.5f;

    /** How far towards white the stroke runs at a lock. */
    private static final float LOCK_WHITE = 0.4f;

    /** How dark the shade under the stroke is, out of 1, so it reads on a bright scene. */
    private static final float SHADE_ALPHA = 0.25f;

    /** How far the shade reaches past the stroke on each side. */
    private static final float SHADE_DP = 1.5f;

    /** How much larger the reticle starts than it ends. */
    private static final float ENTRY_SCALE = 1.35f;

    private static final int STROKE_DP = 2;

    /** The length of the ticks at each side, as a fraction of the reticle. */
    private static final float TICK_FRACTION = 0.14f;

    private static final float CORNER_FRACTION = 0.18f;

    /** Bounds on the reticle, so a camera's metering area does not decide how big it looks. */
    private static final int MIN_SIZE_DP = 64;

    private static final int MAX_SIZE_DP = 112;

    /** White, while the camera is still working on the request. */
    static final int DEFAULT_FOCUSING_COLOR = 0xFFFFFFFF;

    /** Amber, once the camera reports it converged. */
    static final int DEFAULT_LOCKED_COLOR = 0xFFFFD54F;

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Darkens softly under the stroke. */
    private final Paint mShade = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Draws the glow round the stroke. */
    private final LightLine mLight;

    /** Reused for every frame, so drawing allocates nothing. */
    private final RectF mReticle = new RectF();

    /** The reticle's outline and ticks, for the shade, the glow and the stroke; reused. */
    private final Path mPath = new Path();

    /** Where the path reaches; reused. */
    private final RectF mBounds = new RectF();

    /** How far through letting go, from 0 to 1, once settled. */
    private float mLetGo;

    /** When the camera reported a lock, for its bloom; -1 for none showing. */
    private long mLockedAt = -1;

    /** The system's animator duration scale, as of the last lock. */
    private float mScale = 1f;

    /** Starts letting go once a lock has been held. */
    private final Handler mMain = new Handler(Looper.getMainLooper());

    /** Starts the animation waiting for a hold to end, or null when none is. */
    @Nullable private Runnable mPendingStart;

    @ColorInt private int mFocusingColor = DEFAULT_FOCUSING_COLOR;

    @ColorInt private int mLockedColor = DEFAULT_LOCKED_COLOR;

    /** The colour being drawn now: one of the two above. */
    @ColorInt private int mColor = DEFAULT_FOCUSING_COLOR;

    private float mCenterX;

    private float mCenterY;

    /** The reticle's side at rest, in pixels, already clamped to the bounds above. */
    private float mSize;

    /** 0 while closing on the point, 1 once settled on it. */
    private float mConvergence;

    private float mAlpha;

    /** The running animation, cancelled when a new one starts. */
    @Nullable private ValueAnimator mAnimator;

    /** Whether the reticle stays up in the locked colour until let go: a long press held there. */
    private boolean mHeld;

    public FocusReticle(@NonNull Context context) {
        super(context);
        mPaint.setStyle(Paint.Style.STROKE);
        mPaint.setStrokeWidth(dp(STROKE_DP));
        mPaint.setStrokeCap(Paint.Cap.ROUND);
        mShade.setStyle(Paint.Style.STROKE);
        mShade.setStrokeCap(Paint.Cap.ROUND);
        mShade.setColor(0xFF000000);
        mLight = new LightLine(context, new Palette(context));
        // Drawn over the preview, and never in the way of a tap meant for it.
        setClickable(false);
        setFocusable(false);
        setWillNotDraw(false);
    }

    /** The colours for a request in progress and for one the camera locked onto. */
    public void setColors(@ColorInt int focusing, @ColorInt int locked) {
        mFocusingColor = focusing;
        mLockedColor = locked;
        invalidate();
    }

    /**
     * Shows the reticle closing on an area the camera has started focusing on.
     *
     * @param area where the camera is focusing, in this view's coordinates
     */
    @UiThread
    public void showAt(@NonNull RectF area) {
        mCenterX = area.centerX();
        mCenterY = area.centerY();
        mSize = Math.max(dp(MIN_SIZE_DP),
                Math.min(Math.min(area.width(), area.height()), dp(MAX_SIZE_DP)));
        mColor = mFocusingColor;
        mHeld = false;
        mLetGo = 0f;
        mLockedAt = -1;
        // Restarted rather than continued: a new request is aimed somewhere else.
        animate(converging(), Motion.MORPH_MILLIS, 0, null);
    }

    /**
     * Takes the reticle away, confirming the point first if the camera locked onto it.
     *
     * @param locked what the camera reported, not what the touch hoped for
     */
    @UiThread
    public void settle(boolean locked) {
        if (mHeld || (mAlpha <= 0f && mConvergence <= 0f)) {
            return;
        }
        mColor = locked ? mLockedColor : mFocusingColor;
        // Snapped to rest, because a camera can answer before the entry finishes.
        mConvergence = 1f;
        mAlpha = 1f;
        mLetGo = 0f;
        if (locked) {
            mScale = Motion.durationScale(getContext());
            mLockedAt = AnimationUtils.currentAnimationTimeMillis();
            Haptics.found(this);
        }
        animate(lettingGo(), Motion.CLEAR_MILLIS, locked ? HOLD_MILLIS : 0, () -> {
            mConvergence = 0f;
            mAlpha = 0f;
            mLockedAt = -1;
        });
        // A lock's colour and bloom show now; nothing animates through the hold to draw them.
        invalidate();
    }

    /**
     * Keeps the reticle up, at rest in the locked colour, where the focus and exposure are held,
     * until {@link #release()}. A request shown meanwhile replaces it.
     */
    @UiThread
    public void hold() {
        mHeld = true;
        // A lock the camera reported just before is waiting out its hold to let go, which would
        // take the held reticle away with it.
        cancelAnimation();
        mColor = mLockedColor;
        mConvergence = 1f;
        mAlpha = 1f;
        mLetGo = 0f;
        invalidate();
    }

    /** Takes a held reticle away. */
    @UiThread
    public void release() {
        if (!mHeld) {
            return;
        }
        mHeld = false;
        // Let go as a settled reticle is, opening part way back out as it fades.
        mLetGo = 0f;
        animate(lettingGo(), Motion.CLEAR_MILLIS, 0, () -> {
            mConvergence = 0f;
            mAlpha = 0f;
            mLockedAt = -1;
        });
    }

    /** Whether the reticle is held up. */
    @VisibleForTesting
    boolean isHeld() {
        return mHeld;
    }

    /**
     * Puts the reticle in a state without animating to it, for a screenshot test.
     *
     * @param convergence 0 for the start of the entry, 1 for at rest
     */
    @VisibleForTesting
    void showStatic(@NonNull RectF area, boolean locked, float convergence) {
        mCenterX = area.centerX();
        mCenterY = area.centerY();
        mSize = Math.max(dp(MIN_SIZE_DP),
                Math.min(Math.min(area.width(), area.height()), dp(MAX_SIZE_DP)));
        mColor = locked ? mLockedColor : mFocusingColor;
        mConvergence = convergence;
        mAlpha = 1f;
        mLetGo = 0f;
        mLockedAt = -1;
        invalidate();
    }

    /** Closes on the point on the shared spring, a touch past it and back, fading in first. */
    private ValueAnimator converging() {
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setInterpolator(Motion::spring);
        animator.addUpdateListener(value -> {
            mConvergence = (float) value.getAnimatedValue();
            mAlpha = Math.min(1f, value.getAnimatedFraction() / FADE_IN);
            invalidate();
        });
        return animator;
    }

    /** Opens part way back out as it fades, as the language's clear does. */
    private ValueAnimator lettingGo() {
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.addUpdateListener(value -> {
            mLetGo = (float) value.getAnimatedValue();
            invalidate();
        });
        return animator;
    }

    /** Stops the running animation, and one still waiting out a hold to start. */
    private void cancelAnimation() {
        if (mAnimator != null) {
            mAnimator.cancel();
            mAnimator = null;
        }
        if (mPendingStart != null) {
            mMain.removeCallbacks(mPendingStart);
            mPendingStart = null;
        }
    }

    private void animate(@NonNull ValueAnimator animator, long duration, long delay,
            @Nullable Runnable onEnd) {
        cancelAnimation();
        animator.setDuration(duration);
        if (onEnd != null) {
            animator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator ignored) {
                    onEnd.run();
                    invalidate();
                }
            });
        }
        mAnimator = animator;
        if (delay > 0) {
            // Held in real time rather than the animator's own delay, which the system's
            // animator duration scale would cut to nothing with animations off.
            mPendingStart = animator::start;
            mMain.postDelayed(mPendingStart, delay);
        } else {
            animator.start();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mLight.attach(this);
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        float u = mLetGo;
        float alpha = Math.min(1f, Math.max(0f, mAlpha)) * (1f - u * u * u);
        if (alpha <= 0f || mSize <= 0f) {
            return;
        }
        mLight.beginFrame();

        // Enters larger than it ends and closes on the point; a square that merely appeared
        // would read as a label rather than an act. Letting go, it opens part way back out.
        float back = Motion.CLEAR_REVERSE * Motion.smoothstep(0f, 1f, u);
        float convergence = mConvergence * (1f - back);
        float scale = ENTRY_SCALE + (1f - ENTRY_SCALE) * convergence;
        float half = mSize * scale / 2f;
        mReticle.set(mCenterX - half, mCenterY - half, mCenterX + half, mCenterY + half);

        float corner = mSize * CORNER_FRACTION;
        float tick = mSize * TICK_FRACTION;
        mPath.rewind();
        mPath.addRoundRect(mReticle, corner, corner, Path.Direction.CW);
        mPath.moveTo(mReticle.left, mCenterY);
        mPath.lineTo(mReticle.left + tick, mCenterY);
        mPath.moveTo(mReticle.right - tick, mCenterY);
        mPath.lineTo(mReticle.right, mCenterY);
        mPath.moveTo(mCenterX, mReticle.top);
        mPath.lineTo(mCenterX, mReticle.top + tick);
        mPath.moveTo(mCenterX, mReticle.bottom - tick);
        mPath.lineTo(mCenterX, mReticle.bottom);

        // A lock blooms: the glow brightens and the stroke runs white-hot for a moment.
        float bloom = 0f;
        if (mLockedAt >= 0) {
            float since = Motion.elapsed(AnimationUtils.currentAnimationTimeMillis(), mLockedAt,
                    mScale);
            if (since < LOCK_BLOOM_MILLIS * 3) {
                bloom = (float) Math.exp(-Motion.sq(since / LOCK_BLOOM_MILLIS));
                ViewCompat.postInvalidateOnAnimation(this);
            }
        }

        float stroke = dp(STROKE_DP);
        mShade.setStrokeWidth(stroke + 2 * dp(SHADE_DP));
        mShade.setAlpha(Math.round(255 * SHADE_ALPHA * alpha));
        canvas.drawPath(mPath, mShade);

        mBounds.set(mReticle);
        mLight.drawPathGlow(canvas, mPath, mBounds, mColor, dp(GLOW_DP),
                GLOW_ALPHA * alpha * (1f + LOCK_GLOW * bloom));

        mPaint.setColor(Palette.mix(mColor, 0xFFFFFFFF, LOCK_WHITE * bloom));
        mPaint.setAlpha(Math.round(255 * alpha * (mColor >>> 24) / 255f));
        canvas.drawPath(mPath, mPaint);
    }

    private float dp(float value) {
        return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }
}
