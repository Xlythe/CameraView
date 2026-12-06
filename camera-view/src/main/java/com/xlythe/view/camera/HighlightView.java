package com.xlythe.view.camera;

import static com.xlythe.view.camera.ui.LightLine.EDGE_DP;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_ALPHA;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_DP;
import static com.xlythe.view.camera.ui.LightLine.GLOW_ALPHA;
import static com.xlythe.view.camera.ui.LightLine.GLOW_DP;
import static com.xlythe.view.camera.ui.Motion.ARRIVAL;
import static com.xlythe.view.camera.ui.Motion.CLEAR_MILLIS;
import static com.xlythe.view.camera.ui.Motion.ENDED;
import static com.xlythe.view.camera.ui.Motion.FLOW_PER_SECOND;
import static com.xlythe.view.camera.ui.Motion.MORPH_MILLIS;
import static com.xlythe.view.camera.ui.Motion.REVEAL_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SCRIM_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SETTLE_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SWEEP_DELAY_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SWEEP_MILLIS;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.AnimationUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.core.view.ViewCompat;

import com.xlythe.view.camera.ui.Contour;
import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.LightLine;
import com.xlythe.view.camera.ui.LightWash;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.ui.Palette;
import com.xlythe.view.camera.ui.Scrim;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Makes something the app found in the camera's preview glow, in the look a selected object has:
 * a seed of light grows out onto its outline, the rest of the preview dims, a band of light
 * crosses it, and the outline settles into a glow as the phone ticks. As the outline moves, the
 * glow follows it; let go, it pulls back in and fades.
 *
 * <p>It can show a match first, as the barcode highlight shows a code: what lies inside four
 * corners lifts out of the scene, squared up and enlarged in the middle of the view, above the
 * dimmed preview. An outline set while a match is up takes over once the match has been seen:
 * the match goes back into its place, and the glow grows out from it onto the outline.</p>
 *
 * <p>Lay it over the camera view at the same size. Outlines are in this view's coordinates, or
 * a mask's with a mapping onto the view, as a frame's
 * {@link FrameStream.Frame#getFrameToViewTransform()} gives. It draws light and shade only, so
 * what was found is the app's to say. Its colours follow the theme's
 * {@code colorControlActivated}, and its dimming the theme's {@code backgroundDimAmount}, as the
 * rest of the library's highlights do.</p>
 */
@UiThread
public class HighlightView extends View {
    /** How many points an outline is given, so a seed can be pulled onto it point for point. */
    @VisibleForTesting
    static final int POINTS = 256;
    /**
     * How long a match is shown before an outline takes over, in milliseconds: its lift, and a
     * moment to be seen.
     */
    @VisibleForTesting
    static final long MATCH_MILLIS = MORPH_MILLIS + 600;
    /** The radius of the ring an outline grows from when there is no match to grow from, in dp. */
    private static final float SEED_DP = 10f;
    /** How quickly the glow catches up with a moving outline: its easing's time constant, in ms. */
    private static final float FOLLOW_MILLIS = 70f;
    /** How far an outline may move, against its size, before its colours start flowing again. */
    private static final float STILL = 0.05f;
    /** How close to the view's edge an outline runs along it, and so isn't lit there, in dp. */
    private static final float EDGE_MARGIN_DP = 2f;
    /** How wide the band of light crossing an outline is at the least, in dp. */
    private static final float SWEEP_DP = 48f;
    /** How far along its side each of the lifted match's brackets reaches. */
    private static final float ARM = 0.22f;
    /** The shortest a bracket's arm is, in dp. */
    private static final float MIN_ARM_DP = 12f;
    /** The longest a bracket's arm is, in dp. */
    private static final float MAX_ARM_DP = 32f;
    /** The radius of a bracket's bend, in dp. */
    private static final float BEND_DP = 4f;
    /** The radius of the lifted match's corners, in dp. */
    private static final float CARD_RADIUS_DP = 12f;
    /** The narrowest the band of light across the lifted match is, in dp. */
    private static final float CARD_SWEEP_DP = 24f;
    /** The share of the lift over which the match's pixels fade in over the scene's. */
    private static final float CARD_FADE_IN = 0.12f;
    /** Where in the return the match's pixels start fading into the scene's. */
    private static final float CARD_FADE_OUT = 0.7f;
    /** How much brighter a glow is as it lands. */
    private static final float LANDING_GLOW = 0.6f;

    /** Traces masks off the main thread: one thread, which ends when idle. */
    @Nullable
    private static Executor sWorker;

    /** Pixels per dp. */
    private final float mDensity;
    /** The light the glow and the match's edge are drawn in. */
    private final LightLine mLine;
    /** Dims the preview round what is highlighted. */
    private final Scrim mScrim;
    /** The band of light that crosses what is highlighted once it lands. */
    private final LightWash mWash;
    /** Hands traced masks back, and ticks. */
    private final Handler mMain = new Handler(Looper.getMainLooper());
    /** Ticks for an outline landing, unless it was let go of first. */
    private final Runnable mOutlineTick = this::outlineTick;
    /** Ticks for a match landing, unless it was put back first. */
    private final Runnable mMatchTick = this::matchTick;
    /** This view's bounds; reused. */
    private final RectF mBounds = new RectF();
    /** Where an outline reaches; reused. */
    private final RectF mOutlineBounds = new RectF();
    /** The glow's shape this frame, for the band of light; reused. */
    private final Path mOutlinePath = new Path();
    /** The outline's points as drawn this frame, part way from the seed; reused. */
    private final float[] mDrawn = new float[POINTS * 2];

    /** The outline, in this view's coordinates, where it should be; valid while held. */
    private final float[] mTarget = new float[POINTS * 2];
    /** The outline as drawn once grown, easing after the target. */
    private final float[] mShown = new float[POINTS * 2];
    /** What the outline grows from: a ring at its middle, or the match's corners. */
    private final float[] mSeed = new float[POINTS * 2];
    /** Whether an outline is held, as opposed to none or one letting go. */
    private boolean mOutlineHeld;
    /** Whether an outline is drawn: held, waiting for a match to be seen, or letting go. */
    private boolean mOutlineShowing;
    /** When the outline starts growing; later than when it was set while a match is seen. */
    private long mOutlineAt;
    /** When the outline started letting go, or -1 while it is held. */
    private long mOutlineLostAt = -1;
    /** How many times the colours come round the outline. */
    private int mCycles = 1;
    /** Whether the current outline has ticked. */
    private boolean mOutlineTicked;
    /** Counts outlines set, so a mask traced after a newer outline was set is dropped. */
    private int mGeneration;

    /** The match's pixels, squared up, or null with no match shown. */
    @Nullable
    private Bitmap mCard;
    /** Draws the match's pixels onto its corners, or null with no match shown. */
    @Nullable
    private BitmapShader mCardShader;
    /** Fills the match's corners with its pixels. */
    private final Paint mCardPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** The match's pixels' corners in their own bitmap; reused. */
    private final float[] mCardSource = new float[8];
    /** Maps the match's pixels onto where they are drawn; reused. */
    private final Matrix mCardMatrix = new Matrix();
    /** The match's shape as drawn, rounded as it lifts; reused. */
    private final Path mCardPath = new Path();
    /** Where the match reaches as drawn; reused. */
    private final RectF mCardBounds = new RectF();
    /** The match's corners in the scene, in this view's coordinates, clockwise from top left. */
    private final float[] mMatchScene = new float[8];
    /** The match's corners as last drawn. */
    private final float[] mMatchDrawn = new float[8];
    /** The lifted match's size, across then down; reused. */
    private final float[] mCardSize = new float[2];
    /** Where each of the match's brackets ends, for drawing the four as one light. */
    private final int[] mRunEnds = new int[4];
    /** The match's width over its height, measured along its own sides. */
    private float mCardAspect = 1f;
    /** Whether a match is held up, as opposed to none, or one going back or about to. */
    private boolean mMatchHeld;
    /** Whether a match is drawn: held, or going back. */
    private boolean mMatchShowing;
    /** When the match started lifting. */
    private long mMatchAt;
    /** When the match starts going back, or -1 while it stays up. */
    private long mMatchBackAt = -1;
    /** Whether the current match has ticked. */
    private boolean mMatchTicked;

    /** How far the colours had flowed when they last started, in cycles. */
    private float mFlowFrom;
    /** When the colours last started flowing. */
    private long mFlowStart;
    /** When the last frame was drawn, for easing; 0 before the first. */
    private long mLastDrawAt;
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
        Palette palette = new Palette(context);
        mLine = new LightLine(context, palette);
        mScrim = new Scrim(context);
        mWash = new LightWash(palette);
        // Light and shade over the preview; what was found is the app's to say.
        ViewCompat.setImportantForAccessibility(this, ViewCompat.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /**
     * Makes a shape glow along its outline, or lets the glow go given null.
     *
     * <p>A new outline grows out of a seed, or out of the match shown, and ticks as it lands.
     * While one is shown, a new outline moves the glow onto it, without growing or ticking again,
     * so an app can give one for every frame it analyzes. A shape in several pieces glows round
     * its largest.</p>
     *
     * @param outline the shape, in this view's coordinates, or null to let go
     */
    public void setOutline(@Nullable Path outline) {
        mGeneration++;
        float[] points = outline == null ? null : flatten(outline);
        if (points == null) {
            letGoOutline();
        } else {
            showOutline(points);
        }
    }

    /**
     * Makes a subject glow along the outline of a mask, as a segmenter gives one: the subject is
     * where the mask is opaque. The mask is traced off the main thread and the glow follows once
     * it is; otherwise this is {@link #setOutline(Path)}, round the mask's largest piece. Where
     * the subject runs out of view, it isn't lit along the view's edge.
     *
     * @param mask the mask; read before this returns, so it may be reused after
     * @param maskToView maps the mask's pixels onto this view
     */
    public void setOutline(@NonNull Bitmap mask, @NonNull Matrix maskToView) {
        final int generation = ++mGeneration;
        final int width = mask.getWidth();
        final int height = mask.getHeight();
        final byte[] alpha = alphaOf(mask);
        final Matrix toView = new Matrix(maskToView);
        worker().execute(new Runnable() {
            @Override
            public void run() {
                final float[] traced = trace(alpha, width, height);
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (generation != mGeneration) {
                            return;
                        }
                        if (traced == null) {
                            letGoOutline();
                            return;
                        }
                        toView.mapPoints(traced);
                        showOutline(clockwise(traced));
                    }
                });
            }
        });
    }

    /**
     * Shows a match: what lies inside four corners of a picture lifts out of the preview, squared
     * up and enlarged in the middle of this view, above the dimmed preview, and the phone ticks
     * as it lands. It stays up until {@link #clearMatch()}, or until an outline takes over once
     * it has been seen. A match given while one is up replaces its pixels where they float.
     *
     * @param picture what the match was found in, such as the frame text was read from
     * @param corners its four corners in the picture's pixels, x then y, clockwise from its top
     *     left as it reads
     * @param pictureToView maps the picture's pixels onto this view
     */
    public void setMatch(@NonNull Bitmap picture, @NonNull float[] corners,
            @NonNull Matrix pictureToView) {
        if (corners.length < 8) {
            throw new IllegalArgumentException("A match needs four corners, x then y");
        }
        float width = BarcodeGeometry.width(corners);
        float height = BarcodeGeometry.height(corners);
        int[] size = BarcodeGeometry.liftSize(width, height);
        mCard = squareUp(picture, corners, size[0], size[1]);
        mCardShader = new BitmapShader(mCard, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        mCardPaint.setShader(mCardShader);
        mCardAspect = height > 0f ? width / height : 1f;
        pictureToView.mapPoints(mMatchScene, 0, corners, 0, 4);
        // Up, or about to go back as an outline takes over: the new pixels take its place.
        boolean up = mMatchHeld || (mMatchShowing && mOutlineHeld);
        if (!up) {
            long now = now();
            mScale = Motion.durationScale(getContext());
            mMatchAt = now;
            mMatchBackAt = -1;
            mMatchTicked = false;
            mMatchHeld = true;
            mMatchShowing = true;
            startFlow(now);
            mMain.removeCallbacks(mMatchTick);
            if (mScale <= 0f) {
                matchTick();
            } else {
                mMain.postDelayed(mMatchTick, Math.round(ARRIVAL * MORPH_MILLIS * mScale));
            }
        }
        invalidate();
    }

    /** Puts the match shown back into its place in the preview, where it fades. */
    public void clearMatch() {
        if (!mMatchHeld) {
            return;
        }
        mMatchHeld = false;
        mMatchBackAt = now();
        mMain.removeCallbacks(mMatchTick);
        invalidate();
    }

    /** Whether anything is drawn: an outline or a match, held or going. */
    @VisibleForTesting
    boolean isShowing() {
        return mOutlineShowing || mMatchShowing;
    }

    /** The outline the glow is heading for, in this view's coordinates, or null. */
    @VisibleForTesting
    @Nullable
    float[] outlineTarget() {
        return mOutlineHeld ? mTarget.clone() : null;
    }

    /** What the outline grows from. */
    @VisibleForTesting
    @NonNull
    float[] seed() {
        return mSeed.clone();
    }

    /** When the outline starts growing. */
    @VisibleForTesting
    long outlineStartsAt() {
        return mOutlineAt;
    }

    /** The match's pixels, squared up, or null. */
    @VisibleForTesting
    @Nullable
    Bitmap card() {
        return mCard;
    }

    /** The match's corners as last drawn, in this view's coordinates. */
    @VisibleForTesting
    @NonNull
    float[] matchDrawn() {
        return mMatchDrawn.clone();
    }

    /** Whether a match is held up. */
    @VisibleForTesting
    boolean isMatchHeld() {
        return mMatchHeld;
    }

    /** Sets where masks are traced; tests trace on their own thread. */
    @VisibleForTesting
    static synchronized void setWorker(@Nullable Executor executor) {
        sWorker = executor;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mLine.attach(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        mMain.removeCallbacks(mOutlineTick);
        mMain.removeCallbacks(mMatchTick);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        if (!mOutlineShowing && !mMatchShowing) {
            return;
        }
        long now = now();
        float sinceLast = mLastDrawAt == 0 ? ENDED : Motion.elapsed(now, mLastDrawAt, mScale);
        mLastDrawAt = now;
        mBounds.set(0, 0, getWidth(), getHeight());
        mLine.beginFrame();
        float flow = flow(now);
        boolean animating = isFlowing(now);

        // The match's dimming covers the whole preview, and gives way to the outline's as the
        // match goes back and the glow comes in.
        float outlineScrim = outlineScrim(now);
        if (mOutlineShowing && now >= mOutlineAt) {
            animating |= drawOutline(canvas, now, sinceLast, outlineScrim, flow);
        } else if (mOutlineShowing) {
            // Waiting for the match to be seen, it follows the subject meanwhile.
            follow(sinceLast);
            animating = true;
        }
        if (mMatchShowing) {
            float scrim = matchScrim(now) * (1f - outlineScrim);
            if (scrim > 0.004f) {
                mScrim.draw(canvas, mBounds, scrim);
            }
            animating |= drawMatch(canvas, now, flow);
        }
        if (animating) {
            ViewCompat.postInvalidateOnAnimation(this);
        }
    }

    /**
     * Draws the outline: the dimming with it cut out, the band of light across it, and the glow
     * round it, all part way from the seed as it grows or lets go.
     *
     * @return whether it is still moving
     */
    private boolean drawOutline(@NonNull Canvas canvas, long now, float sinceLast, float scrim,
            float flow) {
        float letGo = outlineLetGo(now);
        if (letGo >= 1f) {
            mOutlineShowing = false;
            return false;
        }
        boolean moving = follow(sinceLast);
        float t = Motion.elapsed(now, mOutlineAt, mScale);
        float pull = Motion.pull(t, letGo);
        float visible = 1f - letGo * letGo * letGo;
        float settle = Motion.easeInOut(Math.min(1f, t / MORPH_MILLIS));
        float bloom = mOutlineHeld ? Motion.bloom(t) : 0f;
        for (int i = 0; i < POINTS * 2; i++) {
            mDrawn[i] = Motion.lerp(mSeed[i], mShown[i], pull);
        }

        if (scrim > 0.004f) {
            mScrim.drawAround(canvas, mBounds, mDrawn, POINTS, scrim);
        }

        // One band of light crosses it once it lands.
        float sweep = (t - SWEEP_DELAY_MILLIS) / SWEEP_MILLIS;
        if (mOutlineHeld && sweep > 0f && sweep < 1f) {
            mOutlinePath.rewind();
            Scrim.addPolygon(mOutlinePath, mDrawn, POINTS);
            bound(mDrawn, mOutlineBounds);
            mWash.drawSweep(canvas, mOutlinePath, mOutlineBounds, sweep, SWEEP_DP * mDensity,
                    visible);
        }

        float[] points = mLine.points();
        float[] widths = mLine.widths();
        float[] alphas = mLine.alphas();
        float[] heats = mLine.heats();
        float[] phases = mLine.phases();
        System.arraycopy(mDrawn, 0, points, 0, POINTS * 2);
        float margin = EDGE_MARGIN_DP * mDensity;
        float right = getWidth() - margin;
        float bottom = getHeight() - margin;
        for (int i = 0; i < POINTS; i++) {
            float x = mShown[i * 2];
            float y = mShown[i * 2 + 1];
            // Along the view's edge the subject carries on out of view rather than ending.
            boolean edge = x < margin || y < margin || x > right || y > bottom;
            widths[i] = 1f;
            alphas[i] = (edge ? 1f - settle : 1f) * visible;
            heats[i] = Motion.lerp(0.6f, 0f, settle) + 0.9f * bloom;
            phases[i] = mCycles * i / (float) POINTS - flow;
        }
        float glowWidth = Motion.lerp(GLOW_DP, EDGE_GLOW_DP, settle) * mDensity;
        float glow = Motion.lerp(GLOW_ALPHA, EDGE_GLOW_ALPHA, settle) * (1f + LANDING_GLOW * bloom);
        mLine.draw(canvas, POINTS, true, 1f, EDGE_DP * mDensity, glowWidth, Math.min(1f, glow));
        return moving || t < Math.max(MORPH_MILLIS, REVEAL_MILLIS) || !mOutlineHeld;
    }

    /**
     * Draws the match: its pixels on their way up, floating or going back, the light across
     * them, and its brackets growing into the edge round them.
     *
     * @return whether it is still moving
     */
    private boolean drawMatch(@NonNull Canvas canvas, long now, float flow) {
        boolean back = mMatchBackAt >= 0 && now >= mMatchBackAt;
        float t = Motion.elapsed(now, back ? mMatchBackAt : mMatchAt, mScale);
        float span = Math.min(1f, t / MORPH_MILLIS);
        if (back && span >= 1f) {
            mMatchShowing = false;
            mCard = null;
            mCardShader = null;
            mCardPaint.setShader(null);
            return false;
        }
        float lift = back ? liftWhenBack() * (1f - Motion.spring(span)) : Motion.spring(span);
        float settled = Math.max(0f, Math.min(1f, lift));
        cardSize(mCardAspect, mCardSize);
        BarcodeGeometry.lift(mMatchScene, lift, getWidth() / 2f, getHeight() / 2f,
                mCardSize[0], mCardSize[1], mMatchDrawn);
        float cardOpacity = back
                ? 1f - Motion.smoothstep(CARD_FADE_OUT, 1f, span)
                : Motion.smoothstep(0f, CARD_FADE_IN, span);

        Bitmap card = mCard;
        BitmapShader shader = mCardShader;
        if (card != null && shader != null && cardOpacity > 0.004f) {
            BarcodeGeometry.roundedQuad(mCardPath, mMatchDrawn,
                    CARD_RADIUS_DP * mDensity * settled);
            float w = card.getWidth();
            float h = card.getHeight();
            mCardSource[0] = 0f;
            mCardSource[1] = 0f;
            mCardSource[2] = w;
            mCardSource[3] = 0f;
            mCardSource[4] = w;
            mCardSource[5] = h;
            mCardSource[6] = 0f;
            mCardSource[7] = h;
            mCardMatrix.setPolyToPoly(mCardSource, 0, mMatchDrawn, 0, 4);
            shader.setLocalMatrix(mCardMatrix);
            mCardPaint.setAlpha(Math.round(255 * cardOpacity));
            canvas.drawPath(mCardPath, mCardPaint);
            if (!back) {
                mCardPath.computeBounds(mCardBounds, false);
                mWash.drawSweep(canvas, mCardPath, mCardBounds,
                        (t - SWEEP_DELAY_MILLIS) / SWEEP_MILLIS, CARD_SWEEP_DP * mDensity, 1f);
            }
        }

        float heat = back ? 0f : Motion.bloom(t);
        int added = BarcodeGeometry.brackets(mMatchDrawn, Motion.lerp(ARM, 0.5f, settled),
                MIN_ARM_DP * mDensity, MAX_ARM_DP * mDensity, 1f - settled,
                Motion.lerp(BEND_DP, CARD_RADIUS_DP, settled) * mDensity, mLine.points(), 0);
        look(added, cardOpacity, heat, flow);
        for (int corner = 0; corner < 4; corner++) {
            mRunEnds[corner] = (corner + 1) * BarcodeGeometry.BRACKET_POINTS;
        }
        mLine.drawRuns(canvas, mRunEnds, 4, EDGE_DP * mDensity, EDGE_GLOW_DP * mDensity,
                EDGE_GLOW_ALPHA * (1f + LANDING_GLOW * heat));
        return back || t < Math.max(MORPH_MILLIS, REVEAL_MILLIS);
    }

    /** How far the match had lifted when it started going back. */
    private float liftWhenBack() {
        if (mScale <= 0f) {
            return 1f;
        }
        float up = Math.max(0f, (mMatchBackAt - mMatchAt) / mScale);
        return Motion.spring(Math.min(1f, up / MORPH_MILLIS));
    }

    /** The lifted match's size for a match of this shape, across then down. */
    private void cardSize(float aspect, @NonNull float[] out) {
        float longer = BarcodeHighlight.CARD_SIZE * Math.min(getWidth(), getHeight());
        if (aspect >= 1f) {
            out[0] = longer;
            out[1] = longer / aspect;
        } else {
            out[0] = longer * aspect;
            out[1] = longer;
        }
    }

    /**
     * Gives the match's bracket points their look: coloured by where they are round it, so the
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

    /** Shows an outline: grows it afresh, or moves the glow onto it while one is shown. */
    private void showOutline(@NonNull float[] points) {
        long now = now();
        if (mOutlineHeld) {
            float[] aligned = Contour.alignTo(mTarget, points);
            if (moved(aligned)) {
                startFlow(Math.max(now, mOutlineAt));
            }
            System.arraycopy(aligned, 0, mTarget, 0, POINTS * 2);
            invalidate();
            return;
        }
        mScale = Motion.durationScale(getContext());
        seedFor(points);
        float[] aligned = Contour.alignTo(mSeed, points);
        System.arraycopy(aligned, 0, mTarget, 0, POINTS * 2);
        System.arraycopy(aligned, 0, mShown, 0, POINTS * 2);
        mOutlineAt = now;
        if (mMatchShowing) {
            // The match is seen first, then goes back as the glow grows out of it.
            long seen = mMatchAt + Math.round(MATCH_MILLIS * mScale);
            mOutlineAt = Math.max(now, mMatchBackAt >= 0 ? mMatchBackAt : seen);
            mMatchBackAt = mOutlineAt;
            mMatchHeld = false;
        }
        mCycles = cyclesOf(aligned);
        mOutlineTicked = false;
        mOutlineLostAt = -1;
        mOutlineHeld = true;
        mOutlineShowing = true;
        mLastDrawAt = 0;
        startFlow(mOutlineAt);
        mMain.removeCallbacks(mOutlineTick);
        if (mScale <= 0f) {
            outlineTick();
        } else {
            mMain.postDelayed(mOutlineTick,
                    mOutlineAt - now + Math.round(ARRIVAL * MORPH_MILLIS * mScale));
        }
        invalidate();
    }

    /**
     * Sets what a new outline grows from: the match's corners where one is shown, and a small
     * ring at the outline's middle otherwise.
     */
    private void seedFor(@NonNull float[] points) {
        if (mMatchShowing) {
            float[] quad = Contour.resample(mMatchScene, 4, true, POINTS);
            System.arraycopy(quad, 0, mSeed, 0, POINTS * 2);
            return;
        }
        bound(points, mOutlineBounds);
        float cx = mOutlineBounds.centerX();
        float cy = mOutlineBounds.centerY();
        float radius = SEED_DP * mDensity;
        for (int i = 0; i < POINTS; i++) {
            double angle = 2 * Math.PI * i / POINTS - Math.PI / 2;
            mSeed[i * 2] = cx + radius * (float) Math.cos(angle);
            mSeed[i * 2 + 1] = cy + radius * (float) Math.sin(angle);
        }
    }

    /** Starts letting the outline go, if one is held. */
    private void letGoOutline() {
        if (!mOutlineHeld) {
            return;
        }
        long now = now();
        mOutlineHeld = false;
        mMain.removeCallbacks(mOutlineTick);
        if (now < mOutlineAt) {
            // It never grew, so there's nothing to see go, and the match stays up.
            mOutlineShowing = false;
            if (mMatchShowing && mMatchBackAt == mOutlineAt) {
                mMatchBackAt = -1;
                mMatchHeld = true;
            }
        } else {
            mOutlineLostAt = now;
            startFlow(now);
        }
        invalidate();
    }

    /**
     * Eases the outline drawn after the one set.
     *
     * @return whether it is still catching up
     */
    private boolean follow(float sinceLast) {
        if (!mOutlineHeld) {
            return false;
        }
        float follow = sinceLast >= ENDED ? 1f : 1f - (float) Math.exp(-sinceLast / FOLLOW_MILLIS);
        boolean moving = false;
        for (int i = 0; i < POINTS * 2; i++) {
            float gap = mTarget[i] - mShown[i];
            mShown[i] += gap * follow;
            moving |= Math.abs(gap) > 0.5f;
        }
        return moving;
    }

    /** How dark the outline's dimming is now, against its fullest. */
    private float outlineScrim(long now) {
        if (!mOutlineShowing || now < mOutlineAt) {
            return 0f;
        }
        float letGo = outlineLetGo(now);
        float t = Motion.elapsed(now, mOutlineAt, mScale);
        return Motion.easeOut(t / SCRIM_MILLIS) * (1f - letGo * letGo * letGo);
    }

    /** How dark the match's dimming is now, against its fullest. */
    private float matchScrim(long now) {
        float up = Motion.easeOut(Motion.elapsed(now, mMatchAt, mScale) / SCRIM_MILLIS);
        if (mMatchBackAt < 0 || now < mMatchBackAt) {
            return up;
        }
        return up * (1f - Motion.easeOut(Motion.elapsed(now, mMatchBackAt, mScale)
                / MORPH_MILLIS));
    }

    /** How far through letting go the outline is, from 0 to 1. */
    private float outlineLetGo(long now) {
        return mOutlineLostAt < 0 ? 0f
                : Math.min(1f, Motion.elapsed(now, mOutlineLostAt, mScale) / CLEAR_MILLIS);
    }

    /** Ticks once, as a new outline lands. */
    private void outlineTick() {
        if (mOutlineHeld && !mOutlineTicked) {
            mOutlineTicked = true;
            Haptics.found(this);
        }
    }

    /** Ticks once, as a match lands. */
    private void matchTick() {
        if (mMatchShowing && !mMatchTicked) {
            mMatchTicked = true;
            Haptics.found(this);
        }
    }

    /** Whether a new outline is far enough from the target to count as the subject moving. */
    private boolean moved(@NonNull float[] points) {
        bound(mTarget, mOutlineBounds);
        float size = Math.max(mOutlineBounds.width(), mOutlineBounds.height());
        float cx = mOutlineBounds.centerX();
        float cy = mOutlineBounds.centerY();
        bound(points, mOutlineBounds);
        return Math.hypot(mOutlineBounds.centerX() - cx, mOutlineBounds.centerY() - cy)
                > STILL * size;
    }

    /** How many times the colours come round an outline: once per the library's colour cycle. */
    private int cyclesOf(@NonNull float[] points) {
        float perimeter = 0f;
        for (int i = 0; i < POINTS; i++) {
            int j = (i + 1) % POINTS;
            perimeter += (float) Math.hypot(points[j * 2] - points[i * 2],
                    points[j * 2 + 1] - points[i * 2 + 1]);
        }
        return Math.max(1, Math.round(perimeter / (LightLine.COLOR_CYCLE_DP * mDensity)));
    }

    /** Starts the colours flowing again from where they are, as the highlight changes. */
    private void startFlow(long at) {
        mFlowFrom = flow(Math.min(at, now()));
        mFlowStart = at;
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

    /**
     * The largest closed piece of a path, as {@link #POINTS} evenly spaced points running
     * clockwise on screen, or null if it has none.
     */
    @VisibleForTesting
    @Nullable
    static float[] flatten(@NonNull Path path) {
        PathMeasure measure = new PathMeasure(path, true);
        float[] best = null;
        float bestArea = 0f;
        float[] position = new float[2];
        do {
            float length = measure.getLength();
            if (length <= 0f) {
                continue;
            }
            float[] points = new float[POINTS * 2];
            for (int i = 0; i < POINTS; i++) {
                measure.getPosTan(length * i / POINTS, position, null);
                points[i * 2] = position[0];
                points[i * 2 + 1] = position[1];
            }
            float area = Math.abs(Contour.signedArea(points, POINTS));
            if (area > bestArea) {
                bestArea = area;
                best = points;
            }
        } while (measure.nextContour());
        return best == null ? null : clockwise(best);
    }

    /** An outline turned to run clockwise on screen, as the seeds do. */
    @NonNull
    private static float[] clockwise(@NonNull float[] points) {
        int count = points.length / 2;
        if (Contour.signedArea(points, count) >= 0f) {
            return points;
        }
        float[] reversed = new float[points.length];
        for (int i = 0; i < count; i++) {
            reversed[i * 2] = points[(count - 1 - i) * 2];
            reversed[i * 2 + 1] = points[(count - 1 - i) * 2 + 1];
        }
        return reversed;
    }

    /** A mask's alpha, one byte a pixel, row by row. */
    @NonNull
    private static byte[] alphaOf(@NonNull Bitmap mask) {
        Bitmap readable = mask;
        if (Build.VERSION.SDK_INT >= 26 && mask.getConfig() == Bitmap.Config.HARDWARE) {
            readable = mask.copy(Bitmap.Config.ARGB_8888, false);
        }
        int width = readable.getWidth();
        int height = readable.getHeight();
        int[] row = new int[width];
        byte[] alpha = new byte[width * height];
        for (int y = 0; y < height; y++) {
            readable.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x++) {
                alpha[y * width + x] = (byte) (row[x] >>> 24);
            }
        }
        return alpha;
    }

    /** The outline of a mask's largest piece, in its pixels, or null if it has none. */
    @WorkerThread
    @Nullable
    private static float[] trace(@NonNull byte[] alpha, int width, int height) {
        List<float[]> outlines = Contour.trace(alpha, width, height, POINTS, 1f, 1);
        return outlines.isEmpty() ? null : outlines.get(0);
    }

    /**
     * What lies inside four corners of a picture, squared up into a bitmap of this size: what a
     * match shows as it lifts.
     */
    @NonNull
    private static Bitmap squareUp(@NonNull Bitmap picture, @NonNull float[] corners, int width,
            int height) {
        Bitmap readable = picture;
        if (Build.VERSION.SDK_INT >= 26 && picture.getConfig() == Bitmap.Config.HARDWARE) {
            readable = picture.copy(Bitmap.Config.ARGB_8888, false);
        }
        Bitmap card = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        float[] square = {0f, 0f, width, 0f, width, height, 0f, height};
        Matrix toCard = new Matrix();
        toCard.setPolyToPoly(corners, 0, square, 0, 4);
        new Canvas(card).drawBitmap(readable, toCard, new Paint(Paint.FILTER_BITMAP_FLAG));
        return card;
    }

    /** Bounds points given x then y. */
    private static void bound(@NonNull float[] points, @NonNull RectF out) {
        out.set(points[0], points[1], points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) {
            out.union(points[i], points[i + 1]);
        }
    }

    private static synchronized Executor worker() {
        if (sWorker == null) {
            ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 2, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<Runnable>());
            executor.allowCoreThreadTimeOut(true);
            sWorker = executor;
        }
        return sWorker;
    }

    private static long now() {
        return AnimationUtils.currentAnimationTimeMillis();
    }
}
