package com.xlythe.view.camera;

import static com.xlythe.view.camera.ui.LightLine.EDGE_DP;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_ALPHA;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_DP;
import static com.xlythe.view.camera.ui.Motion.ARRIVAL;
import static com.xlythe.view.camera.ui.Motion.CLEAR_MILLIS;
import static com.xlythe.view.camera.ui.Motion.ENDED;
import static com.xlythe.view.camera.ui.Motion.FLOW_PER_SECOND;
import static com.xlythe.view.camera.ui.Motion.MORPH_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SCRIM_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SETTLE_MILLIS;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.AnimationUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.core.view.ViewCompat;

import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.LightLine;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.ui.Palette;
import com.xlythe.view.camera.ui.Scrim;

/**
 * Highlights an area of the camera's preview that the app chooses, in the barcode highlight's
 * look: brackets of light grow from the area's middle onto its corners, the rest of the preview
 * dims round it, and the phone ticks as they land. As the area moves the brackets follow it, their
 * colours flowing, and once it is let go of they pull back into it and fade.
 *
 * <p>Lay it over the camera view at the same size, and give it areas in the camera view's
 * coordinates: the corners text recognition reports, or a detector's box mapped through
 * {@link FrameStream.Frame#getFrameToViewTransform()}. It draws light and shade only. Its colours
 * follow the theme's {@code colorControlActivated}, and its dimming the theme's
 * {@code backgroundDimAmount}, as the barcode highlight's do.</p>
 */
@UiThread
public class HighlightView extends View {
    /** How far along its side each bracket's arm reaches. */
    private static final float ARM = 0.22f;
    /** The shortest a bracket's arm is, in dp. */
    private static final float MIN_ARM_DP = 12f;
    /** The longest a bracket's arm is, in dp. */
    private static final float MAX_ARM_DP = 32f;
    /** The radius of a bracket's bend, in dp. */
    private static final float BEND_DP = 4f;
    /** How far outside the area the brackets sit, in dp, so they don't cover its edge. */
    private static final float PAD_DP = 6f;
    /** How wide the seed the brackets grow from is, in dp. */
    private static final float SEED_DP = 10f;
    /** How quickly the brackets catch up with a moving area: their easing's time constant, in ms. */
    private static final float FOLLOW_MILLIS = 70f;
    /** How far the area may move, against its size, before its colours start flowing again. */
    private static final float STILL = 0.05f;
    /** How wide the shade under a bracket's light is, in dp. */
    private static final float SHADE_DP = 3.5f;
    /** How wide the shade's soft edge is, in dp. */
    private static final float SHADE_EDGE_DP = 7f;
    /** How dark the shade under a bracket is, out of 1. */
    private static final float SHADE_ALPHA = 0.3f;
    /** How much brighter the highlight's glow is as it lands. */
    private static final float LANDING_GLOW = 0.6f;

    /** Pixels per dp. */
    private final float mDensity;
    /** The light the brackets are drawn in. */
    private final LightLine mLine;
    /** Dims the preview round the highlight. */
    private final Scrim mScrim;
    /** Darkens under the brackets, so their light shows on a white subject. */
    private final Paint mShadePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** The brackets' path for the shade; reused. */
    private final Path mShadePath = new Path();
    /** Where each bracket's run of points ends, for drawing the four as one light. */
    private final int[] mRunEnds = new int[4];
    /** This view's bounds; reused. */
    private final RectF mBounds = new RectF();
    /** Ticks once the brackets land. */
    private final Handler mMain = new Handler(Looper.getMainLooper());
    /** Ticks for the highlight landing, unless it was let go of first. */
    private final Runnable mTick = this::tick;

    /** The area's corners, clockwise from its top left, where it should be; valid while held. */
    private final float[] mTarget = new float[8];
    /** The corners as drawn, easing after the target. */
    private final float[] mShown = new float[8];
    /** The brackets' corners for this frame, grown and padded; reused. */
    private final float[] mCorners = new float[8];

    /** Whether an area is held, as opposed to none or one letting go. */
    private boolean mHeld;
    /** Whether anything is drawn: an area held, or one still letting go. */
    private boolean mShowing;
    /** When the current highlight started growing. */
    private long mShownAt;
    /** When the highlight started letting go, or -1 while it is held. */
    private long mLostAt = -1;
    /** When the last frame was drawn, for easing; 0 before the first. */
    private long mLastDrawAt;
    /** How far the colours had flowed when they last started, in cycles. */
    private float mFlowFrom;
    /** When the colours last started flowing. */
    private long mFlowStart;
    /** Whether the current highlight has ticked. */
    private boolean mTicked;
    /** The system's animator duration scale, read as each highlight starts; 0 with them off. */
    private float mScale = 1f;

    public HighlightView(@NonNull Context context) {
        this(context, null);
    }

    public HighlightView(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public HighlightView(@NonNull Context context, @Nullable AttributeSet attrs,
            int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mDensity = context.getResources().getDisplayMetrics().density;
        mLine = new LightLine(context, new Palette(context));
        mScrim = new Scrim(context);
        mShadePaint.setStyle(Paint.Style.STROKE);
        mShadePaint.setStrokeCap(Paint.Cap.ROUND);
        mShadePaint.setStrokeJoin(Paint.Join.ROUND);
        mShadePaint.setColor(Color.BLACK);
        // Light and shade over the preview; what was found is the app's to say.
        ViewCompat.setImportantForAccessibility(this, ViewCompat.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /**
     * Highlights an area of this view, or lets go of the highlight given null.
     *
     * <p>A new highlight grows onto the area and ticks as it lands. While one is shown, a new
     * area moves it there, without growing or ticking again.</p>
     *
     * @param area the area, in this view's coordinates, or null to let go
     */
    public void setHighlight(@Nullable RectF area) {
        long now = now();
        if (area == null) {
            if (mHeld) {
                mHeld = false;
                mLostAt = now;
                mMain.removeCallbacks(mTick);
                startFlow(now);
                invalidate();
            }
            return;
        }
        float[] corners = {area.left, area.top, area.right, area.top,
                area.right, area.bottom, area.left, area.bottom};
        boolean fresh = !mShowing || (!mHeld && letGo(now) >= 1f);
        if (fresh) {
            // Nothing drawn: grow afresh from the area's middle.
            mScale = Motion.durationScale(getContext());
            System.arraycopy(corners, 0, mShown, 0, 8);
            mShownAt = now;
            mLastDrawAt = 0;
            mTicked = false;
            startFlow(now);
        } else if (moved(corners)) {
            startFlow(now);
        }
        System.arraycopy(corners, 0, mTarget, 0, 8);
        mHeld = true;
        mShowing = true;
        mLostAt = -1;
        if (fresh) {
            mMain.removeCallbacks(mTick);
            if (mScale <= 0f) {
                tick();
            } else {
                mMain.postDelayed(mTick, Math.round(ARRIVAL * MORPH_MILLIS * mScale));
            }
        }
        invalidate();
    }

    /** The area highlighted, or null when none is. */
    @Nullable
    public RectF getHighlight() {
        return mHeld ? new RectF(mTarget[0], mTarget[1], mTarget[4], mTarget[5]) : null;
    }

    /** Whether anything is drawn: a highlight, or one still letting go. */
    @VisibleForTesting
    boolean isShowing() {
        return mShowing;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mLine.attach(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        mMain.removeCallbacks(mTick);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        if (!mShowing) {
            return;
        }
        long now = now();
        float sinceLast = mLastDrawAt == 0 ? ENDED : Motion.elapsed(now, mLastDrawAt, mScale);
        mLastDrawAt = now;
        float letGo = mHeld ? 0f : letGo(now);
        if (letGo >= 1f) {
            mShowing = false;
            return;
        }
        boolean animating = false;
        if (mHeld) {
            float follow = sinceLast >= ENDED ? 1f
                    : 1f - (float) Math.exp(-sinceLast / FOLLOW_MILLIS);
            for (int i = 0; i < 8; i++) {
                float gap = mTarget[i] - mShown[i];
                mShown[i] += gap * follow;
                animating |= Math.abs(gap) > 0.5f;
            }
        }
        float t = Motion.elapsed(now, mShownAt, mScale);
        float opacity = 1f - letGo * letGo * letGo;
        float pull = Motion.pull(t, letGo);
        float heat = mHeld ? Motion.bloom(t) : 0f;
        mBounds.set(0, 0, getWidth(), getHeight());

        // The brackets grow from a seed at the area's middle onto its corners, a little outside.
        float width = mShown[2] - mShown[0];
        float height = mShown[5] - mShown[1];
        float seed = Math.min(1f, SEED_DP * mDensity / Math.max(1f, Math.max(width, height)));
        float grow = Motion.lerp(seed, 1f, pull);
        float pad = PAD_DP * mDensity * grow;
        float cx = (mShown[0] + mShown[2]) / 2f;
        float cy = (mShown[1] + mShown[5]) / 2f;
        float halfWidth = width / 2f * grow + pad;
        float halfHeight = height / 2f * grow + pad;
        mCorners[0] = cx - halfWidth;
        mCorners[1] = cy - halfHeight;
        mCorners[2] = cx + halfWidth;
        mCorners[3] = cy - halfHeight;
        mCorners[4] = cx + halfWidth;
        mCorners[5] = cy + halfHeight;
        mCorners[6] = cx - halfWidth;
        mCorners[7] = cy + halfHeight;

        // The preview dims round the highlight as it lands, and brightens as it lets go.
        float scrim = Motion.easeOut(t / SCRIM_MILLIS) * opacity;
        if (scrim > 0.004f) {
            mScrim.drawAround(canvas, mBounds, mCorners, 4, scrim);
        }

        mLine.beginFrame();
        int count = BarcodeGeometry.brackets(mCorners, ARM, MIN_ARM_DP * mDensity,
                MAX_ARM_DP * mDensity, 1f, BEND_DP * mDensity, mLine.points(), 0);
        shade(canvas, opacity);
        look(count, opacity, heat, flow(now));
        for (int corner = 0; corner < 4; corner++) {
            mRunEnds[corner] = (corner + 1) * BarcodeGeometry.BRACKET_POINTS;
        }
        mLine.drawRuns(canvas, mRunEnds, 4, EDGE_DP * mDensity, EDGE_GLOW_DP * mDensity,
                EDGE_GLOW_ALPHA * (1f + LANDING_GLOW * heat));

        animating |= t < Math.max(MORPH_MILLIS, SCRIM_MILLIS) || !mHeld || isFlowing(now);
        if (animating) {
            ViewCompat.postInvalidateOnAnimation(this);
        }
    }

    /** Darkens softly under the brackets: light added to a white subject would not show. */
    private void shade(@NonNull Canvas canvas, float opacity) {
        float[] points = mLine.points();
        mShadePath.rewind();
        for (int corner = 0; corner < 4; corner++) {
            int start = corner * BarcodeGeometry.BRACKET_POINTS;
            mShadePath.moveTo(points[start * 2], points[start * 2 + 1]);
            for (int i = start + 1; i < start + BarcodeGeometry.BRACKET_POINTS; i++) {
                mShadePath.lineTo(points[i * 2], points[i * 2 + 1]);
            }
        }
        mShadePaint.setStrokeWidth(SHADE_EDGE_DP * mDensity);
        mShadePaint.setAlpha(Math.round(255 * SHADE_ALPHA * 0.4f * opacity));
        canvas.drawPath(mShadePath, mShadePaint);
        mShadePaint.setStrokeWidth(SHADE_DP * mDensity);
        mShadePaint.setAlpha(Math.round(255 * SHADE_ALPHA * opacity));
        canvas.drawPath(mShadePath, mShadePaint);
    }

    /**
     * Gives the bracket points their look: coloured by where they are round the area, so the
     * colours run on from one bracket to the next.
     */
    private void look(int count, float opacity, float heat, float flow) {
        float[] points = mLine.points();
        float[] widths = mLine.widths();
        float[] alphas = mLine.alphas();
        float[] heats = mLine.heats();
        float[] phases = mLine.phases();
        float cycle = LightLine.COLOR_CYCLE_DP * mDensity;
        float along = 0f;
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                along += (float) Math.hypot(points[i * 2] - points[i * 2 - 2],
                        points[i * 2 + 1] - points[i * 2 - 1]);
            }
            widths[i] = 1f;
            alphas[i] = opacity;
            heats[i] = heat;
            phases[i] = along / cycle + flow;
        }
    }

    /** Ticks once, as a new highlight lands. */
    private void tick() {
        if (mHeld && !mTicked) {
            mTicked = true;
            Haptics.found(this);
        }
    }

    /** How far through letting go the highlight is, from 0 to 1. */
    private float letGo(long now) {
        return mLostAt < 0 ? 0f : Math.min(1f, Motion.elapsed(now, mLostAt, mScale) / CLEAR_MILLIS);
    }

    /** Whether new corners are far enough from the target to count as the area moving. */
    private boolean moved(@NonNull float[] corners) {
        float size = Math.max(mTarget[2] - mTarget[0], mTarget[5] - mTarget[1]);
        float dx = (corners[0] + corners[2]) / 2f - (mTarget[0] + mTarget[2]) / 2f;
        float dy = (corners[1] + corners[5]) / 2f - (mTarget[1] + mTarget[5]) / 2f;
        return Math.hypot(dx, dy) > STILL * size;
    }

    /** Starts the colours flowing again from where they are, as the highlight changes. */
    private void startFlow(long now) {
        mFlowFrom = flow(now);
        mFlowStart = now;
    }

    /**
     * How far the colours have flowed, in cycles: on at the live pace while a change lands, then
     * easing to a stop.
     */
    private float flow(long now) {
        if (mScale <= 0f) {
            return mFlowFrom;
        }
        float t = Motion.elapsed(now, mFlowStart, mScale);
        float live = ARRIVAL * MORPH_MILLIS;
        if (t <= live) {
            return mFlowFrom + FLOW_PER_SECOND * t / 1000f;
        }
        return Motion.settlingFlow(mFlowFrom + FLOW_PER_SECOND * live / 1000f, t - live);
    }

    /** Whether the colours are still flowing. */
    private boolean isFlowing(long now) {
        return mScale > 0f && Motion.elapsed(now, mFlowStart, mScale)
                < ARRIVAL * MORPH_MILLIS + 5 * SETTLE_MILLIS;
    }

    private static long now() {
        return AnimationUtils.currentAnimationTimeMillis();
    }
}
