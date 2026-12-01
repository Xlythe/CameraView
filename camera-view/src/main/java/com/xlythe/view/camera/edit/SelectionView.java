package com.xlythe.view.camera.edit;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RecordingCanvas;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.AnimationUtils;

import androidx.annotation.ColorInt;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.core.view.ViewCompat;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The overlay a user picks an object with: a tap on it, or a loop drawn around it. It sits over
 * the picture, as {@link OverlayView} does, at the picture's size set with
 * {@link #setCanvasSize}, and reports the tap or the loop in the picture's pixels, ready for
 * {@link ObjectSelector}. Once the app has the {@link Selection}, {@link #setSelection} shows it.
 *
 * <p>A loop is drawn as a line of light that follows the finger, its colours flowing along it and
 * its tail narrowing and fading. Once the finger lifts, the loop closes and a shimmer runs round it
 * while the app works out what it took. When the selection arrives the loop pulls tight onto the
 * object's own outline, the rest of the picture dims, and the outline settles into a glow. A tap
 * shows a ring while it waits, then light spreads from it through the object. Clearing the
 * selection fades it all away. With animations turned off in the system's settings, each of these
 * shows its end at once.</p>
 *
 * <p>The colours are the theme's: {@code colorControlActivated}, unless
 * {@link #setHighlightColor} says otherwise, flowing into {@code colorAccent} or
 * {@code colorPrimary}; the dimming is the theme's {@code backgroundDimAmount}. There is no
 * text.</p>
 */
@UiThread
public class SelectionView extends View {
    /** No finger is down, and nothing is being worked out. */
    static final int GESTURE_NONE = 0;
    /** A finger is down: a tap so far, or a loop being drawn. */
    static final int GESTURE_TOUCHING = 1;
    /** The finger has lifted, and the app is working out what it picked. */
    static final int GESTURE_WAITING = 2;
    /** What the finger drew is fading away: the touch was cancelled, or nothing was picked. */
    static final int GESTURE_FADING = 3;

    /** What the finger is doing, as far as the view shows it. */
    @IntDef({GESTURE_NONE, GESTURE_TOUCHING, GESTURE_WAITING, GESTURE_FADING})
    @Retention(RetentionPolicy.SOURCE)
    @interface GestureState {}

    /** No selection is shown. */
    static final int SHOWING_NOTHING = 0;
    /** A selection is being revealed. */
    static final int SHOWING_REVEAL = 1;
    /** A selection is shown, still. */
    static final int SHOWING_STILL = 2;
    /** The selection shown is fading away. */
    static final int SHOWING_CLEARING = 3;

    /** Where showing a selection has got to. */
    @IntDef({SHOWING_NOTHING, SHOWING_REVEAL, SHOWING_STILL, SHOWING_CLEARING})
    @Retention(RetentionPolicy.SOURCE)
    @interface ShowingState {}

    /** The loop as the finger draws it. */
    private static final int MARK_STROKE = 0;
    /** The loop, closed, once the finger has lifted. */
    private static final int MARK_LOOP = 1;
    /** A ring round where a tap landed. */
    private static final int MARK_RING = 2;

    /** What a gesture leaves on screen. */
    @IntDef({MARK_STROKE, MARK_LOOP, MARK_RING})
    @Retention(RetentionPolicy.SOURCE)
    private @interface Mark {}

    /**
     * How far apart, in pixels of the view, the points kept from a loop are, so a slow finger does
     * not fill the loop with points a few pixels apart.
     */
    private static final float LOOP_SPACING_PX = 4f;
    /**
     * How many points a finished loop and an object's outline have, so that one can be pulled
     * onto the other point for point.
     */
    private static final int LOOP_POINTS = 256;
    /** How many points of a line's core are drawn as one piece. */
    private static final int CORE_PIECE = 4;
    /** How many points of a line's glow are drawn as one piece; the blur hides the joins. */
    private static final int GLOW_PIECE = 16;
    /** How many points the ring shown while a tap is worked out has. */
    private static final int RING_POINTS = 72;
    /** The most outlines drawn round a selection; a loop can take several objects. */
    private static final int MAX_OUTLINES = 6;
    /** The most lines drawn in a frame: the outlines, and a ring or a loop besides. */
    private static final int MAX_LINES = MAX_OUTLINES + 2;
    /** Outlines smaller than this share of the biggest are specks, and are not drawn. */
    private static final float MIN_OUTLINE_SHARE = 0.02f;

    /** How wide the loop's bright core is at the finger, in dp. */
    private static final float STROKE_DP = 4f;
    /** How wide the bright line round a selected object is, in dp. */
    private static final float EDGE_DP = 1.75f;
    /** How wide the loop's glow is drawn before it is blurred, in dp. */
    private static final float GLOW_DP = 10f;
    /** How wide the glow round a selected object is drawn before it is blurred, in dp. */
    private static final float EDGE_GLOW_DP = 6f;
    /** How far the tight glow hugging a line is blurred, in dp. */
    private static final float BLUR_DP = 3.5f;
    /** How far the wide bloom round a line is blurred, in dp. */
    private static final float BLOOM_BLUR_DP = 14f;
    /** How wide the bloom is drawn before it is blurred, against the glow. */
    private static final float BLOOM_WIDTH = 1.8f;
    /** How opaque the bloom is, against the glow. */
    private static final float BLOOM_ALPHA = 0.45f;
    /** The radius of the ring shown while a tap is worked out, in dp. */
    private static final float RING_DP = 18f;
    /** How wide the ring's core is, in dp. */
    private static final float RING_STROKE_DP = 3f;
    /** The radius of the ring a selection set without a gesture grows out from, in dp. */
    private static final float SEED_DP = 10f;
    /** How far along a line its colours take to come round again, in dp. */
    private static final float COLOR_CYCLE_DP = 280f;
    /** How far behind the finger the loop has narrowed most of the way to its tail, in dp. */
    private static final float TAPER_DP = 220f;
    /** How far behind the finger the loop has faded most of the way to its tail, in dp. */
    private static final float FADE_DP = 320f;
    /** How far behind the finger the loop is white-hot, in dp. */
    private static final float HEAT_DP = 30f;
    /** How long the loop's first stretch is, which narrows to a point at its start, in dp. */
    private static final float START_DP = 18f;
    /** How wide the far end of a loop being drawn is, against its head. */
    private static final float TAIL_WIDTH = 0.42f;
    /** How opaque the glow at the far end of a loop being drawn is, against its head. */
    private static final float TAIL_ALPHA = 0.5f;
    /** How far a line's core is mixed towards white, which makes it read as light. */
    private static final float CORE_WHITE = 0.4f;
    /** How opaque the loop's glow is. */
    private static final float GLOW_ALPHA = 1f;
    /** How opaque the glow round a selected object is, once it has settled. */
    private static final float EDGE_GLOW_ALPHA = 0.6f;
    /**
     * How much of the theme's {@code backgroundDimAmount} the rest of the picture is dimmed by. A
     * picture being edited stays readable round its selection.
     */
    private static final float SCRIM_SHARE = 0.8f;
    /** How bright the light that runs through a selected object is at its peak, out of 1. */
    private static final float LIGHT_ALPHA = 0.55f;

    /** How many times a second the colours flow along a line. */
    private static final float FLOW_PER_SECOND = 0.7f;
    /** How long a lifted loop takes to close up, in milliseconds. */
    private static final long CLOSE_MILLIS = 280;
    /** How long the shimmer takes to run once round a waiting loop, in milliseconds. */
    private static final long SHIMMER_MILLIS = 1100;
    /** How long a waiting loop's glow takes to breathe in and out, in milliseconds. */
    private static final long BREATH_MILLIS = 1600;
    /** How long a loop takes to pull tight onto its object, in milliseconds. */
    private static final long MORPH_MILLIS = 900;
    /** How long the light from a tap takes to spread through its object, in milliseconds. */
    private static final long RIPPLE_MILLIS = 760;
    /** How long the rest of the picture takes to dim, in milliseconds. */
    private static final long SCRIM_MILLIS = 450;
    /** When the light sweeps across a revealed object, after the reveal starts, in ms. */
    private static final long SWEEP_DELAY_MILLIS = 520;
    /** How long the light takes to sweep across a revealed object, in milliseconds. */
    private static final long SWEEP_MILLIS = 800;
    /** How quickly the colours stop flowing once a selection is revealed, in milliseconds. */
    private static final long SETTLE_MILLIS = 320;
    /** How long a reveal lasts, to the end of the sweep. */
    private static final long REVEAL_MILLIS = SWEEP_DELAY_MILLIS + SWEEP_MILLIS;
    /** How long a cleared selection takes to let go and fade away, in milliseconds. */
    private static final long CLEAR_MILLIS = 360;
    /**
     * How far back towards where it came from an outline goes as it clears: the reveal run
     * partly backwards, so letting go reads as the opposite of pulling tight.
     */
    private static final float CLEAR_REVERSE = 0.6f;
    /** How far through the pull the outline lands on the object, the moment of the tick. */
    private static final float ARRIVAL = 0.62f;
    /** How white-hot a tap's ring flares as its object arrives, before it grows onto it. */
    private static final float TAP_FLASH = 1.2f;
    /** How long what a finger drew takes to fade away, in milliseconds. */
    private static final long FADE_MILLIS = 220;
    /** How long a ring takes to open out after a tap, in milliseconds. */
    private static final long RING_OPEN_MILLIS = 240;
    /**
     * How long the view waits for {@link #setSelection} after a gesture before it lets the gesture
     * fade, for an app that found nothing and so had no new selection to set.
     */
    private static final long WAIT_TIMEOUT_MILLIS = 12000;
    /** The time passed in when animations are off, past the end of every transition. */
    private static final float ENDED = 1e9f;

    /** Traces outlines off the main thread: one thread, which ends when idle. */
    @Nullable
    private static Executor sWorker;

    /** Hears what the user picks, in the picture's pixels. */
    public interface OnSelectListener {
        /** A tap, at a point of the picture. */
        @UiThread
        void onTap(float x, float y);

        /**
         * A loop drawn around something.
         *
         * @param loop its points, x then y, in the picture's pixels; it closes from the last back
         *     to the first
         */
        @UiThread
        void onLoop(@NonNull float[] loop);
    }

    /** Maps the picture onto the view, fitted inside it and centred. */
    private final Matrix mCanvasToView = new Matrix();
    /** Maps the view back onto the picture. */
    private final Matrix mViewToCanvas = new Matrix();
    /** How far a finger may move and still be tapping, in the view's pixels. */
    private final int mTouchSlop;
    /** Pixels of the view per dp. */
    private final float mDensity;
    /** Hands outlines traced on the worker back to the main thread. */
    private final Handler mMain = new Handler(Looper.getMainLooper());
    /** The one haptic tick of a selection landing on its object. */
    private final Runnable mSettleTick = new Runnable() {
        @Override
        public void run() {
            // The system's touch feedback setting, and the view's own, decide whether it's felt.
            performHapticFeedback(settleFeedback());
        }
    };
    /** Lets the gesture fade when no selection comes, after {@link #WAIT_TIMEOUT_MILLIS}. */
    private final Runnable mWaitTimeout = new Runnable() {
        @Override
        public void run() {
            if (mGesture == GESTURE_WAITING) {
                fadeGesture(AnimationUtils.currentAnimationTimeMillis());
            }
        }
    };

    /** Draws each piece of a line's bright core. */
    private final Paint mCorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Draws each piece of a line's glow. */
    private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Dims the rest of the picture. */
    private final Paint mScrimPaint =
            new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** Cuts the object out of the dimming, along a path. */
    private final Paint mHolePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Cuts the object out of the dimming, along its mask. */
    private final Paint mMaskHolePaint =
            new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** Adds light to the object, through its mask. */
    private final Paint mLightPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** Draws the spark at the finger. */
    private final Paint mSparkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** The path cut out of the dimming while a loop pulls tight. */
    private final Path mHolePath = new Path();
    /** A line drawn as one, for the glow where it cannot be blurred. */
    private final Path mLinePath = new Path();
    /** Where a layer or blur is needed, in the view's pixels; reused every frame. */
    private final RectF mBounds = new RectF();
    /** Where the picture is in the view; reused every frame. */
    private final RectF mPictureBounds = new RectF();
    /** Moves a shader into place; reused every frame. */
    private final Matrix mShaderMatrix = new Matrix();
    /** Maps the shown mask onto the view; reused every frame. */
    private final Matrix mMaskMatrix = new Matrix();
    /** A point mapped into the view; reused every frame. */
    private final float[] mPoint = new float[2];

    /** The palette the lines' colours flow through, round and round. */
    private final int[] mPalette = new int[3];
    /** The theme's second colour, which the highlight flows into, or 0 for none. */
    @ColorInt
    private final int mThemeSecondary;
    /** How dark the rest of the picture goes round a selection, out of 1. */
    private final float mDim;
    /**
     * Blurs the glow (a {@code BlurredGlow}), once the view is in a hardware-accelerated window
     * on a release that can blur; otherwise null.
     */
    @Nullable
    private Object mBlurredGlow;
    /** The highlight, which leads the palette. */
    @ColorInt
    private int mHighlight;
    /** A ring of light, the shape of a circle of radius 1; set with the highlight. */
    private RadialGradient mRingShader;
    /** A band of light one unit wide, running along x; set with the highlight. */
    private LinearGradient mSweepShader;
    /** The spark at the finger, of radius 1; set with the highlight. */
    private RadialGradient mSparkShader;

    /** The picture's width, in its pixels. */
    private float mCanvasWidth;
    /** The picture's height, in its pixels. */
    private float mCanvasHeight;
    /** The loop's points so far, x then y, in the view's pixels. */
    private float[] mLoop = new float[64];
    /** How far along the loop each of its points is, in the view's pixels. */
    private float[] mArc = new float[32];
    /** How many numbers of {@link #mLoop} are in use, twice the points. */
    private int mLoopLength;
    /** Whether the finger has moved beyond the touch slop, making this a loop and not a tap. */
    private boolean mDrawingLoop;
    /** The selection set by the app, or null for none. */
    @Nullable
    private Selection mSelection;
    /** Hears what the user picks. */
    @Nullable
    private OnSelectListener mListener;

    /** What the finger is doing. */
    @GestureState
    private int mGesture = GESTURE_NONE;
    /** What the gesture leaves on screen. */
    @Mark
    private int mMark = MARK_STROKE;
    /** When the gesture's state last changed, in animation time. */
    private long mGestureTime;
    /** The system's animator duration scale when the gesture began; 0 means no animation. */
    private float mGestureScale = 1f;
    /** When the colours started flowing along the gesture, in animation time. */
    private long mFlowStart;
    /**
     * The lifted loop with its overshoot and its gap still in, spaced evenly, x then y, in the
     * picture's pixels. It shrinks onto {@link #mClosed} as the loop closes.
     */
    private final float[] mStroke = new float[LOOP_POINTS * 2];
    /** The lifted loop, closed and smoothed, x then y, in the picture's pixels. */
    private final float[] mClosed = new float[LOOP_POINTS * 2];
    /** How wide each point of the lifted loop was as the finger left it. */
    private final float[] mStrokeWidth = new float[LOOP_POINTS];
    /** How opaque each point of the lifted loop was as the finger left it. */
    private final float[] mStrokeAlpha = new float[LOOP_POINTS];
    /** How white-hot each point of the lifted loop was as the finger left it. */
    private final float[] mStrokeHeat = new float[LOOP_POINTS];
    /** Where each point of the lifted loop was in the colour cycle as the finger left it. */
    private final float[] mStrokePhase = new float[LOOP_POINTS];
    /** Where each point of the closed loop is in the colour cycle, a whole number of cycles. */
    private final float[] mClosedPhase = new float[LOOP_POINTS];
    /** Where the tap landed, in the picture's pixels. */
    private float mTapX;
    /** Where the tap landed, in the picture's pixels. */
    private float mTapY;

    /** Counts selections set, so outlines traced for an older one are dropped. */
    private int mGeneration;
    /** Where showing a selection has got to. */
    @ShowingState
    private int mShowing = SHOWING_NOTHING;
    /** When showing the selection last changed state, in animation time. */
    private long mShowingTime;
    /** The system's animator duration scale when the reveal began; 0 means no animation. */
    private float mShowingScale = 1f;
    /** How far into the reveal the selection had got when it began to clear, in milliseconds. */
    private float mClearedAt;
    /** The shown selection's outlines, biggest first, x then y, in the picture's pixels. */
    @NonNull
    private float[][] mOutlines = new float[0][];
    /** Where each outline's points are in the colour cycle. */
    @NonNull
    private float[][] mOutlinePhases = new float[0][];
    /** How much of each outline's points is drawn: none along the picture's edge. */
    @NonNull
    private float[][] mOutlineVisibility = new float[0][];
    /** The shown selection's mask, at about the size it's shown at. */
    @Nullable
    private Bitmap mShownMask;
    /**
     * The shown selection's mask turned inside out, the same size: what the dimming covers, so
     * it's one draw with no layer of its own.
     */
    @Nullable
    private Bitmap mShownScrim;
    /** Pixels of {@link #mShownMask} per pixel of the picture, across. */
    private float mMaskScaleX = 1f;
    /** Pixels of {@link #mShownMask} per pixel of the picture, down. */
    private float mMaskScaleY = 1f;
    /** Whether the reveal spreads light from a tap through the object as its ring grows. */
    private boolean mFromTap;
    /** How wide the outline's core was as the reveal began, in dp: a loop's, or a ring's. */
    private float mMorphCore;
    /** Where the loop was as the reveal began, x then y, in the picture's pixels. */
    private final float[] mMorphFrom = new float[LOOP_POINTS * 2];
    /** How wide each point of the loop was as the reveal began. */
    private final float[] mMorphWidth = new float[LOOP_POINTS];
    /** How opaque each point of the loop was as the reveal began. */
    private final float[] mMorphAlpha = new float[LOOP_POINTS];
    /** How white-hot each point of the loop was as the reveal began. */
    private final float[] mMorphHeat = new float[LOOP_POINTS];
    /** Where each point of the loop was in the colour cycle as the reveal began, before flow. */
    private final float[] mMorphPhase = new float[LOOP_POINTS];
    /** How far the colours had flowed when the reveal began, in cycles. */
    private float mRevealFlow;
    /** Where the light spreads from, in the picture's pixels. */
    private float mOriginX;
    /** Where the light spreads from, in the picture's pixels. */
    private float mOriginY;
    /** How far the light spreads: to the outlines' furthest point, in the picture's pixels. */
    private float mReach;
    /** How dark the rest of the picture was when the reveal began, out of 1. */
    private float mScrimFrom;
    /** The outlines' bounds, in the picture's pixels, which the light sweeps across. */
    private final RectF mOutlineBounds = new RectF();

    /** A line's points, x then y, in the view's pixels, as drawn this frame. */
    private float[] mPoints = new float[LOOP_POINTS * 2];
    /** How wide each point of the line is this frame, against the line's width. */
    private float[] mWidths = new float[LOOP_POINTS];
    /** How opaque each point of the line is this frame. */
    private float[] mAlphas = new float[LOOP_POINTS];
    /** How white-hot each point of the line is this frame. */
    private float[] mHeats = new float[LOOP_POINTS];
    /** Where each point of the line is in the colour cycle this frame. */
    private float[] mPhases = new float[LOOP_POINTS];
    /** Another line's points, in the view's pixels, while the cut-out path is built. */
    private final float[] mScratch = new float[LOOP_POINTS * 2];

    public SelectionView(@NonNull Context context) {
        this(context, null);
    }

    public SelectionView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        mDensity = getResources().getDisplayMetrics().density;
        mCorePaint.setStyle(Paint.Style.STROKE);
        mCorePaint.setStrokeCap(Paint.Cap.ROUND);
        mCorePaint.setStrokeJoin(Paint.Join.ROUND);
        mGlowPaint.setStyle(Paint.Style.STROKE);
        mGlowPaint.setStrokeCap(Paint.Cap.ROUND);
        mGlowPaint.setStrokeJoin(Paint.Join.ROUND);
        mScrimPaint.setColor(Color.BLACK);
        mHolePaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        mMaskHolePaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        mLightPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
        mDim = SCRIM_SHARE * themeFloat(context, android.R.attr.backgroundDimAmount, 0.6f);
        int highlight = Build.VERSION.SDK_INT >= 21 ? DrawingView.themeColor(context,
                android.R.attr.colorControlActivated, Color.WHITE) : Color.WHITE;
        mThemeSecondary = Build.VERSION.SDK_INT >= 21 ? secondary(context, highlight) : 0;
        setHighlightColor(highlight);
    }

    /** Says how big the picture is, in its pixels, which is what touches are reported in. */
    public void setCanvasSize(float width, float height) {
        mCanvasWidth = Math.max(0, width);
        mCanvasHeight = Math.max(0, height);
        layoutCanvas();
        invalidate();
    }

    /**
     * Colours the loop and the glow round a selection; the theme's accent by default. The colours
     * flow from it into the theme's second colour and back.
     */
    public void setHighlightColor(@ColorInt int color) {
        mHighlight = color | 0xFF000000;
        int second = mThemeSecondary != 0 && distance(mThemeSecondary, mHighlight) > 60
                ? mThemeSecondary : rotateHue(mHighlight, 42f);
        // Light is drawn in vivid versions of the theme's hues, which are often muted for text
        // and surfaces and would read as grey once mixed into a glow.
        mPalette[0] = vivid(mHighlight);
        mPalette[1] = vivid(second);
        mPalette[2] = vivid(rotateHue(mHighlight, -38f));
        int light = mix(mHighlight, Color.WHITE, 0.65f);
        int clear = light & 0x00FFFFFF;
        int bright = withAlpha(light, LIGHT_ALPHA);
        mRingShader = new RadialGradient(0, 0, 1, new int[] {clear, clear, bright, clear},
                new float[] {0f, 0.66f, 0.93f, 1f}, Shader.TileMode.CLAMP);
        mSweepShader = new LinearGradient(0, 0, 1, 0, new int[] {clear, bright, clear},
                new float[] {0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        mSparkShader = new RadialGradient(0, 0, 1, new int[] {Color.WHITE,
                withAlpha(mix(mHighlight, Color.WHITE, 0.4f), 0.55f), mHighlight & 0x00FFFFFF},
                new float[] {0f, 0.3f, 1f}, Shader.TileMode.CLAMP);
        mSparkPaint.setShader(mSparkShader);
        invalidate();
    }

    /** The colour of the loop and of the glow round a selection. */
    @ColorInt
    public int getHighlightColor() {
        return mHighlight;
    }

    /**
     * Shows a selection, or nothing for null. After a tap or a loop, this is what ends the wait:
     * the loop pulls tight onto the object, or light spreads from the tap through it, while the
     * rest of the picture dims. Null fades back to the picture.
     */
    public void setSelection(@Nullable Selection selection) {
        boolean waiting = mGesture == GESTURE_WAITING;
        if (selection == mSelection && !waiting) {
            return;
        }
        mSelection = selection;
        mGeneration++;
        long now = AnimationUtils.currentAnimationTimeMillis();
        if (selection == null) {
            if (waiting) {
                fadeGesture(now);
            }
            clearShown(now);
            invalidate();
            return;
        }
        final float[] loop = mMark == MARK_LOOP
                && (waiting || mGesture == GESTURE_FADING) ? mClosed.clone() : null;
        float scale = Math.min(1f, scaleOf(mCanvasToView));
        final float shownScale = scale <= 0 ? 1f : scale;
        final int generation = mGeneration;
        final Selection chosen = selection;
        worker().execute(new Runnable() {
            @Override
            public void run() {
                final Traced traced = trace(chosen, loop, shownScale);
                Runnable deliver = new Runnable() {
                    @Override
                    public void run() {
                        if (generation == mGeneration) {
                            reveal(chosen, traced);
                        }
                    }
                };
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    deliver.run();
                } else {
                    mMain.post(deliver);
                }
            }
        });
    }

    /** The selection set, or null. */
    @Nullable
    public Selection getSelection() {
        return mSelection;
    }

    /** Sets who hears what the user picks. */
    public void setOnSelectListener(@Nullable OnSelectListener listener) {
        mListener = listener;
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        layoutCanvas();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (Build.VERSION.SDK_INT >= 31 && mBlurredGlow == null && isHardwareAccelerated()) {
            mBlurredGlow = new BlurredGlow(MAX_LINES, BLUR_DP * mDensity,
                    BLOOM_BLUR_DP * mDensity);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        mMain.removeCallbacks(mWaitTimeout);
        mMain.removeCallbacks(mSettleTick);
    }

    /** Fits the picture inside the view, centred, as {@link OverlayView} does. */
    private void layoutCanvas() {
        mCanvasToView.reset();
        float width = getWidth();
        float height = getHeight();
        if (mCanvasWidth > 0 && mCanvasHeight > 0 && width > 0 && height > 0) {
            float scale = Math.min(width / mCanvasWidth, height / mCanvasHeight);
            mCanvasToView.setScale(scale, scale);
            mCanvasToView.postTranslate((width - mCanvasWidth * scale) / 2f,
                    (height - mCanvasHeight * scale) / 2f);
        }
        mCanvasToView.invert(mViewToCanvas);
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        long now = AnimationUtils.currentAnimationTimeMillis();
        if (Build.VERSION.SDK_INT >= 31 && mBlurredGlow != null) {
            ((BlurredGlow) mBlurredGlow).reset();
        }
        boolean moving = drawShown(canvas, now);
        moving |= drawGesture(canvas, now);
        if (moving) {
            ViewCompat.postInvalidateOnAnimation(this);
        }
    }

    @Override
    public boolean onTouchEvent(@NonNull MotionEvent event) {
        if (mCanvasWidth <= 0 || mCanvasHeight <= 0) {
            return false;
        }
        long now = AnimationUtils.currentAnimationTimeMillis();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mLoopLength = 0;
                mDrawingLoop = false;
                addPoint(event.getX(), event.getY());
                mMain.removeCallbacks(mWaitTimeout);
                // A new pick puts the old one away as it starts.
                clearShown(now);
                mGesture = GESTURE_TOUCHING;
                mMark = MARK_STROKE;
                mGestureTime = now;
                mFlowStart = now;
                mGestureScale = durationScale();
                return true;
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getHistorySize(); i++) {
                    follow(event.getHistoricalX(i), event.getHistoricalY(i));
                }
                follow(event.getX(), event.getY());
                return true;
            case MotionEvent.ACTION_UP:
                follow(event.getX(), event.getY());
                finish(event.getX(), event.getY(), now);
                return true;
            case MotionEvent.ACTION_CANCEL:
                boolean drawn = mDrawingLoop;
                mDrawingLoop = false;
                if (drawn) {
                    fadeGesture(now);
                } else {
                    mGesture = GESTURE_NONE;
                }
                invalidate();
                return true;
            default:
                return true;
        }
    }

    /** Follows the finger, turning a tap into a loop once it strays past the touch slop. */
    private void follow(float x, float y) {
        if (!mDrawingLoop && Math.hypot(x - mLoop[0], y - mLoop[1]) > mTouchSlop) {
            mDrawingLoop = true;
        }
        float lastX = mLoop[mLoopLength - 2];
        float lastY = mLoop[mLoopLength - 1];
        if (Math.hypot(x - lastX, y - lastY) >= LOOP_SPACING_PX) {
            addPoint(x, y);
            if (mDrawingLoop) {
                invalidate();
            }
        }
    }

    private void addPoint(float x, float y) {
        if (mLoopLength + 2 > mLoop.length) {
            float[] grown = new float[mLoop.length * 2];
            System.arraycopy(mLoop, 0, grown, 0, mLoopLength);
            mLoop = grown;
        }
        int index = mLoopLength / 2;
        if (index >= mArc.length) {
            float[] grown = new float[mArc.length * 2];
            System.arraycopy(mArc, 0, grown, 0, index);
            mArc = grown;
        }
        mArc[index] = index == 0 ? 0 : mArc[index - 1]
                + (float) Math.hypot(x - mLoop[mLoopLength - 2], y - mLoop[mLoopLength - 1]);
        mLoop[mLoopLength++] = x;
        mLoop[mLoopLength++] = y;
        // The arrays each frame draws from grow here, so a frame never has to.
        ensureCapacity(index + 1);
    }

    /** Makes room for a line of this many points in the arrays each frame draws from. */
    private void ensureCapacity(int points) {
        if (mWidths.length >= points) {
            return;
        }
        int size = Math.max(points, mWidths.length * 2);
        mPoints = new float[size * 2];
        mWidths = new float[size];
        mAlphas = new float[size];
        mHeats = new float[size];
        mPhases = new float[size];
    }

    /** Reports the tap or the loop the touch made, in the picture's pixels. */
    private void finish(float x, float y, long now) {
        OnSelectListener listener = mListener;
        boolean loop = mDrawingLoop;
        mDrawingLoop = false;
        mGestureTime = now;
        invalidate();
        if (!loop) {
            float[] point = {x, y};
            mViewToCanvas.mapPoints(point);
            mTapX = point[0];
            mTapY = point[1];
            mMark = MARK_RING;
            if (listener == null) {
                mGesture = GESTURE_NONE;
                return;
            }
            // Waiting before the app hears, as the app may answer at once.
            mGesture = GESTURE_WAITING;
            mMain.postDelayed(mWaitTimeout, WAIT_TIMEOUT_MILLIS);
            // Announced as a click, so accessibility services and an app's click listener hear
            // the tap too.
            performClick();
            listener.onTap(point[0], point[1]);
            return;
        }
        closeLoop();
        mMark = MARK_LOOP;
        if (listener == null) {
            mGesture = GESTURE_WAITING;
            fadeGesture(now);
            return;
        }
        mGesture = GESTURE_WAITING;
        mMain.postDelayed(mWaitTimeout, WAIT_TIMEOUT_MILLIS);
        float[] points = new float[mLoopLength];
        mViewToCanvas.mapPoints(points, 0, mLoop, 0, mLoopLength / 2);
        listener.onLoop(points);
    }

    /**
     * Turns the lifted stroke into a closed loop: spaced evenly, cut where its ends pass closest
     * (dropping an overshoot, or bridging a gap), and smoothed. Keeps how the finger left each
     * point, so the loop can ease from that into its closed form.
     */
    private void closeLoop() {
        int count = mLoopLength / 2;
        float length = mArc[count - 1];
        float cycle = COLOR_CYCLE_DP * mDensity;
        float[] stroke = SelectionContour.resample(mLoop, count, false, LOOP_POINTS);
        // The ends: the closest pair between the first and last thirds of the stroke.
        int first = 0;
        int last = LOOP_POINTS - 1;
        float best = Float.MAX_VALUE;
        for (int i = 0; i < LOOP_POINTS / 3; i++) {
            for (int j = LOOP_POINTS * 2 / 3; j < LOOP_POINTS; j++) {
                float dx = stroke[i * 2] - stroke[j * 2];
                float dy = stroke[i * 2 + 1] - stroke[j * 2 + 1];
                float d = dx * dx + dy * dy;
                if (d < best) {
                    best = d;
                    first = i;
                    last = j;
                }
            }
        }
        float[] section = new float[(last - first + 1) * 2];
        System.arraycopy(stroke, first * 2, section, 0, section.length);
        float[] closed = SelectionContour.resample(section, last - first + 1, true, LOOP_POINTS);
        SelectionContour.smooth(closed, LOOP_POINTS, 3);
        float perimeter = 0;
        for (int i = 0; i < LOOP_POINTS; i++) {
            int j = (i + 1) % LOOP_POINTS;
            perimeter += (float) Math.hypot(closed[j * 2] - closed[i * 2],
                    closed[j * 2 + 1] - closed[i * 2 + 1]);
        }
        int cycles = Math.max(1, Math.round(perimeter / cycle));
        float startPhase = length * first / (LOOP_POINTS - 1f) / cycle;
        for (int i = 0; i < LOOP_POINTS; i++) {
            float along = length * i / (LOOP_POINTS - 1f);
            float behind = length - along;
            mStrokeWidth[i] = strokeWidth(along, behind);
            mStrokeAlpha[i] = strokeAlpha(behind);
            mStrokeHeat[i] = strokeHeat(behind);
            mStrokePhase[i] = along / cycle;
            mClosedPhase[i] = startPhase + cycles * i / (float) LOOP_POINTS;
        }
        mViewToCanvas.mapPoints(mStroke, stroke);
        mViewToCanvas.mapPoints(mClosed, closed);
    }

    /** How wide a point of a loop being drawn is, against the head. */
    private float strokeWidth(float along, float behind) {
        float start = smoothstep(0f, START_DP * mDensity, along);
        float taper = TAIL_WIDTH + (1 - TAIL_WIDTH) * (float) Math.exp(-behind
                / (TAPER_DP * mDensity));
        return (0.15f + 0.85f * start) * taper;
    }

    /** How opaque a point of a loop being drawn is. */
    private float strokeAlpha(float behind) {
        return TAIL_ALPHA + (1 - TAIL_ALPHA) * (float) Math.exp(-behind / (FADE_DP * mDensity));
    }

    /** How white-hot a point of a loop being drawn is. */
    private float strokeHeat(float behind) {
        return (float) Math.exp(-behind / (HEAT_DP * mDensity));
    }

    /** Lets what the gesture drew fade away. */
    private void fadeGesture(long now) {
        mMain.removeCallbacks(mWaitTimeout);
        if (mGesture == GESTURE_NONE || mGesture == GESTURE_FADING) {
            return;
        }
        mGesture = GESTURE_FADING;
        mGestureTime = now;
        mGestureScale = durationScale();
        invalidate();
    }

    /** Starts the shown selection fading away, if one is shown. */
    private void clearShown(long now) {
        int state = showingState(now);
        if (state == SHOWING_NOTHING || state == SHOWING_CLEARING) {
            return;
        }
        mMain.removeCallbacks(mSettleTick);
        mClearedAt = state == SHOWING_STILL ? ENDED : elapsed(now, mShowingTime, mShowingScale);
        mShowing = SHOWING_CLEARING;
        mShowingTime = now;
        mShowingScale = durationScale();
        invalidate();
    }

    /** What the worker traced for a selection. */
    private static final class Traced {
        /** The outlines, biggest first, x then y, in the picture's pixels. */
        @NonNull
        final float[][] outlines;
        /** How much of each outline's points is drawn: none along the picture's edge. */
        @NonNull
        final float[][] visibility;
        /** The mask, at about the size it's shown at. */
        @NonNull
        final Bitmap mask;
        /** The mask turned inside out, the same size. */
        @NonNull
        final Bitmap scrim;

        Traced(@NonNull float[][] outlines, @NonNull float[][] visibility, @NonNull Bitmap mask,
                @NonNull Bitmap scrim) {
            this.outlines = outlines;
            this.visibility = visibility;
            this.mask = mask;
            this.scrim = scrim;
        }
    }

    /**
     * Traces a selection's outlines, turning the biggest to match a loop if there is one, and
     * shrinks its mask to about the size it's shown at.
     */
    @WorkerThread
    @NonNull
    private static Traced trace(@NonNull Selection selection, @Nullable float[] loop,
            float shownScale) {
        byte[] alpha = selection.alpha();
        int width = selection.width();
        int height = selection.height();
        List<float[]> found = SelectionContour.trace(alpha, width, height, LOOP_POINTS,
                MIN_OUTLINE_SHARE, MAX_OUTLINES);
        float[][] outlines = found.toArray(new float[0][]);
        if (loop != null && outlines.length > 0) {
            outlines[0] = SelectionContour.alignTo(loop, outlines[0]);
        }
        float[][] visibility = new float[outlines.length][];
        for (int k = 0; k < outlines.length; k++) {
            visibility[k] = SelectionContour.visibility(outlines[k], width, height);
        }
        Bitmap mask = selection.getMask();
        int shownWidth = Math.max(1, Math.round(width * shownScale));
        int shownHeight = Math.max(1, Math.round(height * shownScale));
        if (shownWidth < width && shownHeight < height) {
            mask = shrink(alpha, width, height, shownWidth, shownHeight, false);
        }
        Bitmap scrim = shrink(alpha, width, height, mask.getWidth(), mask.getHeight(), true);
        return new Traced(outlines, visibility, mask, scrim);
    }

    /**
     * A mask averaged down to a size no bigger, as an alpha-only bitmap.
     *
     * @param inverse whether to turn it inside out, opaque where the mask is clear
     */
    @WorkerThread
    @NonNull
    static Bitmap shrink(@NonNull byte[] alpha, int width, int height, int toWidth,
            int toHeight, boolean inverse) {
        Bitmap mask = Bitmap.createBitmap(toWidth, toHeight, Bitmap.Config.ALPHA_8);
        int[] row = new int[toWidth];
        for (int y = 0; y < toHeight; y++) {
            int y0 = (int) ((long) y * height / toHeight);
            int y1 = Math.max(y0 + 1, (int) ((long) (y + 1) * height / toHeight));
            for (int x = 0; x < toWidth; x++) {
                int x0 = (int) ((long) x * width / toWidth);
                int x1 = Math.max(x0 + 1, (int) ((long) (x + 1) * width / toWidth));
                int sum = 0;
                for (int sy = y0; sy < y1; sy++) {
                    int offset = sy * width;
                    for (int sx = x0; sx < x1; sx++) {
                        sum += alpha[offset + sx] & 0xFF;
                    }
                }
                int average = sum / ((y1 - y0) * (x1 - x0));
                row[x] = (inverse ? 255 - average : average) << 24;
            }
            mask.setPixels(row, 0, toWidth, 0, y, toWidth, 1);
        }
        return mask;
    }

    /** Starts revealing a selection whose outlines have been traced. */
    private void reveal(@NonNull Selection selection, @NonNull Traced traced) {
        long now = AnimationUtils.currentAnimationTimeMillis();
        mMain.removeCallbacks(mWaitTimeout);
        mScrimFrom = scrimNow(now);
        mOutlines = traced.outlines;
        mOutlineVisibility = traced.visibility;
        mShownMask = traced.mask;
        mShownScrim = traced.scrim;
        mMaskScaleX = traced.mask.getWidth() / (float) selection.width();
        mMaskScaleY = traced.mask.getHeight() / (float) selection.height();
        boolean gestureShowing = mGesture == GESTURE_WAITING || mGesture == GESTURE_FADING;
        boolean fromLoop = gestureShowing && mMark == MARK_LOOP;
        mFromTap = gestureShowing && mMark == MARK_RING;
        mRevealFlow = gestureShowing ? flow(now) : 0f;
        float viewScale = Math.max(1e-3f, scaleOf(mCanvasToView));
        boundOutlines();
        if (fromLoop) {
            // The loop as it's drawn now is where the pull starts.
            float opacity = gestureOpacity(now);
            float closing = closing(now);
            float since = elapsed(now, mGestureTime, mGestureScale);
            for (int i = 0; i < LOOP_POINTS; i++) {
                mMorphFrom[i * 2] = lerp(mStroke[i * 2], mClosed[i * 2], closing);
                mMorphFrom[i * 2 + 1] = lerp(mStroke[i * 2 + 1], mClosed[i * 2 + 1], closing);
                mMorphWidth[i] = lerp(mStrokeWidth[i], 1f, closing);
                mMorphAlpha[i] = lerp(mStrokeAlpha[i], 1f, closing) * opacity;
                mMorphHeat[i] = mGesture == GESTURE_WAITING ? loopHeat(i, since, closing)
                        : lerp(mStrokeHeat[i], 0f, closing);
                mMorphPhase[i] = lerp(mStrokePhase[i], mClosedPhase[i], closing);
            }
            mMorphCore = STROKE_DP;
            float[] centre = centroid(mClosed);
            mOriginX = centre[0];
            mOriginY = centre[1];
        } else {
            // A tap's ring, flaring white, or a small ring at the object's middle, grows out onto
            // the outline as a loop pulls in onto it.
            float radius;
            float opacity;
            if (mFromTap) {
                mOriginX = mTapX;
                mOriginY = mTapY;
                radius = ringRadius(now) / viewScale;
                opacity = gestureOpacity(now);
            } else {
                mOriginX = mOutlineBounds.centerX();
                mOriginY = mOutlineBounds.centerY();
                radius = SEED_DP * mDensity / viewScale;
                opacity = 1f;
            }
            for (int i = 0; i < LOOP_POINTS; i++) {
                double angle = 2 * Math.PI * i / LOOP_POINTS - Math.PI / 2;
                mMorphFrom[i * 2] = mOriginX + radius * (float) Math.cos(angle);
                mMorphFrom[i * 2 + 1] = mOriginY + radius * (float) Math.sin(angle);
                mMorphWidth[i] = 1f;
                mMorphAlpha[i] = opacity;
                mMorphHeat[i] = mFromTap ? TAP_FLASH : 0.6f;
                mMorphPhase[i] = i / (float) LOOP_POINTS;
            }
            mMorphCore = mFromTap ? RING_STROKE_DP : EDGE_DP;
            if (mOutlines.length > 0) {
                // Turned to start where the ring starts, so each point travels outwards.
                mOutlines[0] = SelectionContour.alignTo(mMorphFrom, mOutlines[0]);
                mOutlineVisibility[0] = SelectionContour.visibility(mOutlines[0],
                        selection.width(), selection.height());
            }
        }
        float cycle = COLOR_CYCLE_DP * mDensity / viewScale;
        mOutlinePhases = new float[mOutlines.length][];
        for (int k = 0; k < mOutlines.length; k++) {
            float[] outline = mOutlines[k];
            int count = outline.length / 2;
            float perimeter = 0;
            for (int i = 0; i < count; i++) {
                int j = (i + 1) % count;
                perimeter += (float) Math.hypot(outline[j * 2] - outline[i * 2],
                        outline[j * 2 + 1] - outline[i * 2 + 1]);
            }
            int cycles = Math.max(1, Math.round(perimeter / cycle));
            float[] phases = new float[count];
            for (int i = 0; i < count; i++) {
                phases[i] = cycles * i / (float) count;
            }
            mOutlinePhases[k] = phases;
        }
        if (fromLoop && mOutlines.length > 0) {
            // The outline keeps the loop's colours, point for point.
            System.arraycopy(mClosedPhase, 0, mOutlinePhases[0], 0, LOOP_POINTS);
        }
        mReach = 1f;
        for (float[] outline : mOutlines) {
            for (int i = 0; i < outline.length; i += 2) {
                mReach = Math.max(mReach, (float) Math.hypot(outline[i] - mOriginX,
                        outline[i + 1] - mOriginY));
            }
        }
        if (gestureShowing) {
            // The gesture hands over to the reveal; a finger already drawing again carries on.
            mGesture = GESTURE_NONE;
        }
        mShowing = SHOWING_REVEAL;
        mShowingTime = now;
        mShowingScale = durationScale();
        mMain.removeCallbacks(mSettleTick);
        if (mOutlines.length > 0) {
            mMain.postDelayed(mSettleTick,
                    Math.round(ARRIVAL * MORPH_MILLIS * Math.max(0f, mShowingScale)));
        }
        invalidate();
    }

    /** Bounds the outlines, in the picture's pixels, which the light sweeps across. */
    private void boundOutlines() {
        mOutlineBounds.setEmpty();
        for (int k = 0; k < mOutlines.length; k++) {
            float[] outline = mOutlines[k];
            for (int i = 0; i < outline.length; i += 2) {
                if (k == 0 && i == 0) {
                    mOutlineBounds.set(outline[0], outline[1], outline[0], outline[1]);
                } else {
                    mOutlineBounds.union(outline[i], outline[i + 1]);
                }
            }
        }
    }

    /**
     * Draws the selection shown: the dimming with the object cut out of it, the light through the
     * object, and the glow round its outlines.
     *
     * @return whether it is still moving
     */
    private boolean drawShown(@NonNull Canvas canvas, long now) {
        int state = showingState(now);
        Bitmap mask = mShownMask;
        if (state == SHOWING_NOTHING || mask == null) {
            return false;
        }
        boolean clearing = state == SHOWING_CLEARING;
        float t = clearing ? mClearedAt : elapsed(now, mShowingTime, mShowingScale);
        float letGo = clearing
                ? Math.min(1f, elapsed(now, mShowingTime, mShowingScale) / CLEAR_MILLIS) : 0f;
        float visible = 1f - letGo * letGo * letGo;
        float density = mDensity;
        float morph = morphAt(t, letGo);
        float settle = easeInOut(Math.min(1f, t / MORPH_MILLIS));
        float spread = mFromTap ? easeOut(Math.min(1f, t / RIPPLE_MILLIS)) : 1f;
        float radius = Math.max(0.5f, spread * mReach * 1.04f);
        float scrim = lerp(mScrimFrom, mDim, easeOut(Math.min(1f, t / SCRIM_MILLIS)));
        float flow = mRevealFlow + FLOW_PER_SECOND * SETTLE_MILLIS / 1000f
                * (1f - (float) Math.exp(-t / SETTLE_MILLIS));
        float bloom = (float) Math.exp(-sq((t - ARRIVAL * MORPH_MILLIS) / 170f));

        mPictureBounds.set(0, 0, mCanvasWidth, mCanvasHeight);
        mCanvasToView.mapRect(mPictureBounds);
        mMaskMatrix.setScale(1f / mMaskScaleX, 1f / mMaskScaleY);
        mMaskMatrix.postConcat(mCanvasToView);

        // The dimming, with the object cut out: along the loop while it pulls tight, then along
        // the mask, whose edge is the model's own.
        Bitmap scrimMask = mShownScrim;
        if (scrim * visible > 0.002f) {
            mScrimPaint.setAlpha(Math.round(255 * scrim * visible));
            // While the outline moves, pulling tight or letting go, the hole is its path.
            boolean pulling = mOutlines.length > 0 && (t < MORPH_MILLIS || clearing);
            if (pulling && mOutlines.length == 1) {
                // One loop: the picture with the loop as a hole in it, drawn at once.
                morphPoints(morph, mScratch);
                mHolePath.rewind();
                mHolePath.setFillType(Path.FillType.EVEN_ODD);
                mHolePath.addRect(mPictureBounds, Path.Direction.CW);
                addPolygon(mHolePath, mScratch, LOOP_POINTS);
                // A loop reaching past the picture would otherwise dim beyond it.
                canvas.save();
                canvas.clipRect(mPictureBounds);
                canvas.drawPath(mHolePath, mScrimPaint);
                canvas.restore();
            } else if (pulling || scrimMask == null) {
                // Several holes are cut from a layer.
                int layer = InkRenderer.saveLayer(canvas, mPictureBounds, null);
                canvas.drawRect(mPictureBounds, mScrimPaint);
                if (pulling) {
                    mHolePath.rewind();
                    mHolePath.setFillType(Path.FillType.WINDING);
                    for (int k = 0; k < mOutlines.length; k++) {
                        if (k == 0) {
                            morphPoints(morph, mScratch);
                        } else {
                            mCanvasToView.mapPoints(mScratch, 0, mOutlines[k], 0,
                                    mOutlines[k].length / 2);
                        }
                        addPolygon(mHolePath, mScratch, mOutlines[k].length / 2);
                    }
                    canvas.drawPath(mHolePath, mHolePaint);
                } else {
                    canvas.save();
                    canvas.concat(mMaskMatrix);
                    canvas.drawBitmap(mask, 0, 0, mMaskHolePaint);
                    canvas.restore();
                }
                canvas.restoreToCount(layer);
            } else {
                // Settled: the mask turned inside out is the dimming, in one draw.
                canvas.save();
                canvas.concat(mMaskMatrix);
                canvas.drawBitmap(scrimMask, 0, 0, mScrimPaint);
                canvas.restore();
            }
        }

        // Light through the object: the front of the spread from a tap, then one sweep across.
        canvas.save();
        canvas.concat(mMaskMatrix);
        if (mFromTap && spread < 1f) {
            mShaderMatrix.setScale(radius, radius);
            mShaderMatrix.postTranslate(mOriginX, mOriginY);
            mShaderMatrix.postScale(mMaskScaleX, mMaskScaleY);
            mRingShader.setLocalMatrix(mShaderMatrix);
            mLightPaint.setShader(mRingShader);
            mLightPaint.setAlpha(Math.round(255 * visible * (1f - spread * spread)));
            canvas.drawBitmap(mask, 0, 0, mLightPaint);
        }
        float sweep = (t - SWEEP_DELAY_MILLIS) / SWEEP_MILLIS;
        if (sweep > 0f && sweep < 1f) {
            float diagonal = (float) Math.hypot(mOutlineBounds.width(), mOutlineBounds.height());
            float band = Math.max(diagonal * 0.45f, 48 * density / scaleOf(mCanvasToView));
            float travel = easeInOut(sweep) * (diagonal + band * 2) - band;
            // A band leaning a little off upright, crossing from the top left.
            mShaderMatrix.setScale(band, band);
            mShaderMatrix.postRotate(28f);
            mShaderMatrix.postTranslate(mOutlineBounds.left + travel * 0.88f,
                    mOutlineBounds.top + travel * 0.47f);
            mShaderMatrix.postScale(mMaskScaleX, mMaskScaleY);
            mSweepShader.setLocalMatrix(mShaderMatrix);
            mLightPaint.setShader(mSweepShader);
            float strength = (float) Math.sin(Math.PI * sweep);
            mLightPaint.setAlpha(Math.round(255 * visible * strength));
            canvas.drawBitmap(mask, 0, 0, mLightPaint);
        }
        canvas.restore();

        // The glow round each outline.
        for (int k = 0; k < mOutlines.length; k++) {
            float[] outline = mOutlines[k];
            float[] phases = mOutlinePhases[k];
            float[] shown = mOutlineVisibility[k];
            int count = outline.length / 2;
            ensureCapacity(count);
            float core;
            float glowWidth;
            float glow;
            if (k == 0) {
                morphPoints(morph, mPoints);
                for (int i = 0; i < count; i++) {
                    mWidths[i] = lerp(mMorphWidth[i], 1f, settle);
                    mAlphas[i] = lerp(mMorphAlpha[i], shown[i], settle) * visible;
                    mHeats[i] = lerp(mMorphHeat[i], 0f, settle) + 0.9f * bloom;
                    mPhases[i] = lerp(mMorphPhase[i], phases[i], settle) - flow;
                }
                core = lerp(mMorphCore, EDGE_DP, settle) * density;
                glowWidth = lerp(GLOW_DP, EDGE_GLOW_DP, settle) * density;
                glow = lerp(GLOW_ALPHA, EDGE_GLOW_ALPHA, settle) * (1f + 0.6f * bloom);
            } else {
                // Other objects the loop took light up as the first lands.
                mCanvasToView.mapPoints(mPoints, 0, outline, 0, count);
                for (int i = 0; i < count; i++) {
                    mWidths[i] = 1f;
                    mAlphas[i] = settle * shown[i] * visible;
                    mHeats[i] = 0.9f * bloom;
                    mPhases[i] = phases[i] - flow;
                }
                core = EDGE_DP * density;
                glowWidth = EDGE_GLOW_DP * density;
                glow = EDGE_GLOW_ALPHA * (1f + 0.6f * bloom);
            }
            drawLine(canvas, count, true, 1f, core, glowWidth, Math.min(1f, glow));
        }

        if (state == SHOWING_REVEAL && t >= REVEAL_MILLIS) {
            mShowing = SHOWING_STILL;
        }
        return mShowingScale > 0 && (state == SHOWING_REVEAL || state == SHOWING_CLEARING);
    }

    /**
     * How far the main outline has come from where it started, a loop or a ring, onto the object:
     * 0 to 1, a touch past 1 on the spring, and partly back as it lets go.
     *
     * @param t how far into the reveal, in unscaled milliseconds
     * @param letGo how far through clearing, from 0 to 1
     */
    private static float morphAt(float t, float letGo) {
        // Back at a pace that reads before it fades, which it does mostly at the end.
        float eased = letGo * letGo * (3 - 2 * letGo);
        return spring(Math.min(1f, t / MORPH_MILLIS)) * (1f - CLEAR_REVERSE * eased);
    }

    /** The haptic feedback for a selection landing: a confirmation, where the system has one. */
    private static int settleFeedback() {
        if (Build.VERSION.SDK_INT >= 30) {
            return HapticFeedbackConstants.CONFIRM;
        }
        if (Build.VERSION.SDK_INT >= 23) {
            return HapticFeedbackConstants.CONTEXT_CLICK;
        }
        return HapticFeedbackConstants.VIRTUAL_KEY;
    }

    /** The loop's points as it pulls tight, in the view's pixels. */
    private void morphPoints(float morph, @NonNull float[] into) {
        float[] outline = mOutlines[0];
        for (int i = 0; i < LOOP_POINTS; i++) {
            into[i * 2] = lerp(mMorphFrom[i * 2], outline[i * 2], morph);
            into[i * 2 + 1] = lerp(mMorphFrom[i * 2 + 1], outline[i * 2 + 1], morph);
        }
        mCanvasToView.mapPoints(into, 0, into, 0, LOOP_POINTS);
    }

    /**
     * Draws what the finger drew: the loop as it goes, the loop closed and shimmering while the
     * app works, or the ring round a tap.
     *
     * @return whether it is still moving
     */
    private boolean drawGesture(@NonNull Canvas canvas, long now) {
        int gesture = mGesture;
        if (gesture == GESTURE_NONE) {
            return false;
        }
        float opacity = gestureOpacity(now);
        if (gesture == GESTURE_FADING && opacity <= 0f) {
            mGesture = GESTURE_NONE;
            return false;
        }
        boolean moving = mGestureScale > 0;
        float flow = flow(now);
        float density = mDensity;
        float t = elapsed(now, mGestureTime, mGestureScale);
        if (mMark == MARK_STROKE) {
            if (!mDrawingLoop && gesture == GESTURE_TOUCHING) {
                return false;
            }
            int count = mLoopLength / 2;
            float length = mArc[count - 1];
            float cycle = COLOR_CYCLE_DP * density;
            System.arraycopy(mLoop, 0, mPoints, 0, mLoopLength);
            for (int i = 0; i < count; i++) {
                float behind = length - mArc[i];
                mWidths[i] = strokeWidth(mArc[i], behind);
                mAlphas[i] = strokeAlpha(behind) * opacity;
                mHeats[i] = strokeHeat(behind);
                mPhases[i] = mArc[i] / cycle - flow;
            }
            drawLine(canvas, count, false, 0f, STROKE_DP * density, GLOW_DP * density,
                    GLOW_ALPHA);
            // A spark where the finger is.
            float x = mLoop[mLoopLength - 2];
            float y = mLoop[mLoopLength - 1];
            float spark = STROKE_DP * density * 3.2f;
            mShaderMatrix.setScale(spark, spark);
            mShaderMatrix.postTranslate(x, y);
            mSparkShader.setLocalMatrix(mShaderMatrix);
            mSparkPaint.setAlpha(Math.round(255 * opacity));
            canvas.drawCircle(x, y, spark, mSparkPaint);
            return moving;
        }
        if (mMark == MARK_LOOP) {
            float closing = closing(now);
            float breath = moving
                    ? 0.82f + 0.18f * (float) Math.cos(2 * Math.PI * t / BREATH_MILLIS) : 1f;
            for (int i = 0; i < LOOP_POINTS; i++) {
                mPoints[i * 2] = lerp(mStroke[i * 2], mClosed[i * 2], closing);
                mPoints[i * 2 + 1] = lerp(mStroke[i * 2 + 1], mClosed[i * 2 + 1], closing);
                mWidths[i] = lerp(mStrokeWidth[i], 1f, closing);
                mAlphas[i] = lerp(mStrokeAlpha[i], 1f, closing) * opacity;
                mHeats[i] = loopHeat(i, t, closing);
                mPhases[i] = lerp(mStrokePhase[i], mClosedPhase[i], closing) - flow;
            }
            mCanvasToView.mapPoints(mPoints, 0, mPoints, 0, LOOP_POINTS);
            drawLine(canvas, LOOP_POINTS, true, closing, STROKE_DP * density,
                    GLOW_DP * density, GLOW_ALPHA * breath);
            return moving;
        }
        mPoint[0] = mTapX;
        mPoint[1] = mTapY;
        mCanvasToView.mapPoints(mPoint);
        ringPoints(mPoint[0], mPoint[1], ringRadius(now), opacity, flow);
        if (moving) {
            float lap = (t / (SHIMMER_MILLIS * 0.8f)) % 1f;
            for (int i = 0; i < RING_POINTS; i++) {
                float along = Math.abs(i / (float) RING_POINTS - lap);
                along = Math.min(along, 1f - along);
                mHeats[i] = 1.2f * (float) Math.exp(-sq(along / 0.08f));
            }
        }
        float breath = moving
                ? 0.8f + 0.2f * (float) Math.cos(2 * Math.PI * t / BREATH_MILLIS) : 1f;
        drawLine(canvas, RING_POINTS, true, 1f, RING_STROKE_DP * density, GLOW_DP * density,
                GLOW_ALPHA * breath);
        return moving;
    }

    /**
     * How white-hot a point of a lifted loop is: the heat the finger left fading as the loop
     * closes, and the shimmer that then runs round it.
     *
     * @param t how long ago the finger lifted, in unscaled milliseconds
     */
    private float loopHeat(int i, float t, float closing) {
        float heat = lerp(mStrokeHeat[i], 0f, closing);
        if (mGestureScale <= 0) {
            return heat;
        }
        float shimmer = smoothstep(CLOSE_MILLIS * 0.5f, CLOSE_MILLIS * 1.5f, t);
        float lap = ((t - CLOSE_MILLIS * 0.5f) / SHIMMER_MILLIS) % 1f;
        float along = Math.abs(i / (float) LOOP_POINTS - (lap < 0 ? lap + 1f : lap));
        along = Math.min(along, 1f - along);
        return heat + shimmer * 1.1f * (float) Math.exp(-sq(along / 0.045f));
    }

    /** Fills the line arrays with a ring round a point of the view. */
    private void ringPoints(float x, float y, float radius, float opacity, float flow) {
        for (int i = 0; i < RING_POINTS; i++) {
            double angle = 2 * Math.PI * i / RING_POINTS - Math.PI / 2;
            mPoints[i * 2] = x + radius * (float) Math.cos(angle);
            mPoints[i * 2 + 1] = y + radius * (float) Math.sin(angle);
            mWidths[i] = 1f;
            mAlphas[i] = opacity;
            mHeats[i] = 0f;
            mPhases[i] = i / (float) RING_POINTS - flow;
        }
    }

    /** The waiting ring's radius now, in the view's pixels: it opens out, then breathes. */
    private float ringRadius(long now) {
        float t = elapsed(now, mGestureTime, mGestureScale);
        float open = easeOutBack(Math.min(1f, t / RING_OPEN_MILLIS));
        float breath = mGestureScale > 0
                ? 1f + 0.07f * (float) Math.sin(2 * Math.PI * t / BREATH_MILLIS) : 1f;
        return RING_DP * mDensity * open * breath;
    }

    /** How far a lifted loop has closed, from 0 to 1. */
    private float closing(long now) {
        return easeOut(Math.min(1f, elapsed(now, mGestureTime, mGestureScale) / CLOSE_MILLIS));
    }

    /** How opaque what the finger drew is now: fully, unless it is fading. */
    private float gestureOpacity(long now) {
        if (mGesture != GESTURE_FADING) {
            return 1f;
        }
        float t = elapsed(now, mGestureTime, mGestureScale) / FADE_MILLIS;
        return Math.max(0f, 1f - t);
    }

    /** How far the colours have flowed along the gesture, in cycles. */
    private float flow(long now) {
        if (mGestureScale <= 0) {
            return 0f;
        }
        return FLOW_PER_SECOND * (now - mFlowStart) / 1000f / mGestureScale;
    }

    /** How dark the dimming is now, out of 1, so a new reveal can start from it. */
    private float scrimNow(long now) {
        int state = showingState(now);
        if (state == SHOWING_NOTHING) {
            return 0f;
        }
        if (state == SHOWING_CLEARING) {
            float fade = 1f - Math.min(1f, elapsed(now, mShowingTime, mShowingScale)
                    / CLEAR_MILLIS);
            return lerp(mScrimFrom, mDim, easeOut(Math.min(1f, mClearedAt / SCRIM_MILLIS)))
                    * fade * fade;
        }
        float t = elapsed(now, mShowingTime, mShowingScale);
        return lerp(mScrimFrom, mDim, easeOut(Math.min(1f, t / SCRIM_MILLIS)));
    }

    /** Where showing the selection has got to by now, moving on from finished transitions. */
    @ShowingState
    private int showingState(long now) {
        if (mShowing == SHOWING_REVEAL
                && elapsed(now, mShowingTime, mShowingScale) >= REVEAL_MILLIS) {
            mShowing = SHOWING_STILL;
        } else if (mShowing == SHOWING_CLEARING
                && elapsed(now, mShowingTime, mShowingScale) >= CLEAR_MILLIS) {
            mShowing = SHOWING_NOTHING;
            mShownMask = null;
            mShownScrim = null;
            mOutlines = new float[0][];
            mOutlinePhases = new float[0][];
            mOutlineVisibility = new float[0][];
        }
        return mShowing;
    }

    /**
     * Draws a line of light through the points in the line arrays: a blurred glow in the colours
     * of the palette, under a core that is nearly white.
     *
     * @param closed whether the line runs back from its last point to its first
     * @param closing how opaque that last piece is, as a lifted loop closes
     * @param core how wide the core is, in the view's pixels
     * @param glowWidth how wide the glow is before it is blurred, in the view's pixels
     * @param glow how opaque the glow is
     */
    private void drawLine(@NonNull Canvas canvas, int count, boolean closed, float closing,
            float core, float glowWidth, float glow) {
        if (count < 2) {
            return;
        }
        float minX = Float.MAX_VALUE;
        float minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            minX = Math.min(minX, mPoints[i * 2]);
            maxX = Math.max(maxX, mPoints[i * 2]);
            minY = Math.min(minY, mPoints[i * 2 + 1]);
            maxY = Math.max(maxY, mPoints[i * 2 + 1]);
        }
        float pad = glowWidth * BLOOM_WIDTH + BLOOM_BLUR_DP * mDensity * 3;
        mBounds.set(minX - pad, minY - pad, maxX + pad, maxY + pad);
        int segments = closed ? count : count - 1;

        if (glow > 0.004f) {
            if (Build.VERSION.SDK_INT >= 31 && mBlurredGlow != null
                    && canvas.isHardwareAccelerated()
                    && ((BlurredGlow) mBlurredGlow).hasRoom()) {
                // A wide, soft bloom under a tight glow, both added to the picture as light.
                BlurredGlow blurred = (BlurredGlow) mBlurredGlow;
                Canvas bloom = blurred.begin(true, mBounds);
                drawPieces(bloom, segments, count, closing, glowWidth * BLOOM_WIDTH,
                        glow * BLOOM_ALPHA, false);
                blurred.end(true, canvas);
                Canvas tight = blurred.begin(false, mBounds);
                drawPieces(tight, segments, count, closing, glowWidth, glow, false);
                blurred.end(false, canvas);
                blurred.next();
            } else {
                // Without a blur, the glow is the line drawn wide a few times over, fainter
                // each time, leaving out the pieces that aren't shown.
                mLinePath.rewind();
                boolean drawing = false;
                float opacity = 0f;
                for (int s = 0; s < segments; s++) {
                    int a = s;
                    int b = (s + 1) % count;
                    float alpha = Math.min(mAlphas[a], mAlphas[b]) * (b == 0 ? closing : 1f);
                    if (alpha <= 0.004f) {
                        drawing = false;
                        continue;
                    }
                    if (!drawing) {
                        mLinePath.moveTo(mPoints[a * 2], mPoints[a * 2 + 1]);
                        drawing = true;
                    }
                    mLinePath.lineTo(mPoints[b * 2], mPoints[b * 2 + 1]);
                    opacity = Math.max(opacity, alpha);
                }
                mGlowPaint.setColor(mPalette[0]);
                for (int pass = 0; pass < 3; pass++) {
                    mGlowPaint.setStrokeWidth(glowWidth * (0.7f + pass * 0.9f));
                    mGlowPaint.setAlpha(Math.round(255 * glow * opacity * (0.3f - pass * 0.09f)));
                    canvas.drawPath(mLinePath, mGlowPaint);
                }
            }
        }

        drawPieces(canvas, segments, count, closing, core, 1f, true);
    }

    /** Draws a line piece by piece, each in its own width, opacity and colour. */
    private void drawPieces(@NonNull Canvas canvas, int segments, int count, float closing,
            float width, float opacity, boolean isCore) {
        Paint paint = isCore ? mCorePaint : mGlowPaint;
        // A few points to a piece, each piece one path in one width, opacity and colour: the
        // steps between pieces are too small to see, and far fewer draws reach the GPU.
        int step = isCore ? CORE_PIECE : GLOW_PIECE;
        boolean closes = segments == count;
        int open = closes ? count - 1 : segments;
        for (int start = 0; start < open; start += step) {
            drawPiece(canvas, paint, start, Math.min(open, start + step), count, width, opacity,
                    isCore);
        }
        if (closes) {
            // The piece that closes the loop fades in as a lifted loop closes.
            drawPiece(canvas, paint, count - 1, count, count, width, opacity * closing, isCore);
        }
    }

    /** Draws the points from {@code start} to {@code end} as one path, in their middle's look. */
    private void drawPiece(@NonNull Canvas canvas, @NonNull Paint paint, int start, int end,
            int count, float width, float opacity, boolean isCore) {
        int middle = (start + end) / 2 % count;
        int after = (middle + 1) % count;
        float alpha = (mAlphas[middle] + mAlphas[after]) * 0.5f * opacity;
        if (alpha <= 0.004f) {
            return;
        }
        int color = palette((mPhases[middle] + mPhases[after]) * 0.5f);
        if (isCore) {
            float heat = Math.min(1f, (mHeats[middle] + mHeats[after]) * 0.5f);
            color = mix(color, Color.WHITE, CORE_WHITE + (1f - CORE_WHITE) * heat * 0.85f);
        }
        paint.setColor(color);
        if (isCore) {
            // The core stays solid down the tail, which the glow fades and the width narrows,
            // so its overlapping pieces never show as beads; it fades only as a whole.
            alpha = Math.min(1f, alpha / TAIL_ALPHA);
        }
        paint.setAlpha(Math.min(255, Math.round(255 * alpha)));
        paint.setStrokeWidth(Math.max(0.5f, width * (mWidths[middle] + mWidths[after]) * 0.5f));
        mLinePath.rewind();
        mLinePath.moveTo(mPoints[start * 2], mPoints[start * 2 + 1]);
        for (int i = start + 1; i <= end; i++) {
            int at = i % count;
            mLinePath.lineTo(mPoints[at * 2], mPoints[at * 2 + 1]);
        }
        canvas.drawPath(mLinePath, paint);
    }

    /** The palette's colour at a point of its cycle, which repeats every 1. */
    @ColorInt
    private int palette(float phase) {
        float p = (phase - (float) Math.floor(phase)) * mPalette.length;
        int i = Math.min(mPalette.length - 1, (int) p);
        float f = p - i;
        f = f * f * (3 - 2 * f);
        return mix(mPalette[i], mPalette[(i + 1) % mPalette.length], f);
    }

    /** Adds a closed polygon to a path. */
    private static void addPolygon(@NonNull Path path, @NonNull float[] points, int count) {
        path.moveTo(points[0], points[1]);
        for (int i = 1; i < count; i++) {
            path.lineTo(points[i * 2], points[i * 2 + 1]);
        }
        path.close();
    }

    /**
     * How far into a transition {@code now} is, in its unscaled milliseconds; far past its end
     * when animations are off.
     */
    private static float elapsed(long now, long start, float scale) {
        if (scale <= 0f) {
            return ENDED;
        }
        return Math.max(0f, (now - start) / scale);
    }

    /** The system's animator duration scale, which is 0 when animations are turned off. */
    private float durationScale() {
        if (Build.VERSION.SDK_INT >= 33) {
            return ValueAnimator.getDurationScale();
        }
        if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) {
            // Off for this process, which battery saver does without touching the setting.
            return 0f;
        }
        if (Build.VERSION.SDK_INT >= 17) {
            return Settings.Global.getFloat(getContext().getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        }
        // Animators had no scale to turn them off with before API 17 kept it here.
        return 1f;
    }

    /** The worker outlines are traced on. */
    @NonNull
    private static synchronized Executor worker() {
        if (sWorker == null) {
            ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 3, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<Runnable>(), new ThreadFactory() {
                        @Override
                        public Thread newThread(@NonNull Runnable runnable) {
                            Thread thread = new Thread(runnable, "SelectionView");
                            thread.setDaemon(true);
                            return thread;
                        }
                    });
            executor.allowCoreThreadTimeOut(true);
            sWorker = executor;
        }
        return sWorker;
    }

    /** Traces outlines on another executor, or on the default worker again for null. */
    @VisibleForTesting
    static synchronized void setWorker(@Nullable Executor executor) {
        sWorker = executor;
    }

    /** The theme's second colour that differs from the highlight, or 0 if there is none. */
    @RequiresApi(21)
    @ColorInt
    private static int secondary(@NonNull Context context, @ColorInt int highlight) {
        int accent = DrawingView.themeColor(context, android.R.attr.colorAccent, 0);
        if (accent != 0 && distance(accent, highlight) > 60) {
            return accent;
        }
        int primary = DrawingView.themeColor(context, android.R.attr.colorPrimary, 0);
        if (primary != 0 && distance(primary, highlight) > 60) {
            return primary;
        }
        return 0;
    }

    private static float themeFloat(@NonNull Context context, int attribute, float fallback) {
        TypedArray array = context.obtainStyledAttributes(new int[] {attribute});
        try {
            return array.getFloat(0, fallback);
        } finally {
            array.recycle();
        }
    }

    /** The scale a matrix maps by, across. */
    private static float scaleOf(@NonNull Matrix matrix) {
        return matrix.mapRadius(1f);
    }

    /** The middle of a closed line's points. */
    @NonNull
    private static float[] centroid(@NonNull float[] points) {
        float x = 0;
        float y = 0;
        int count = points.length / 2;
        for (int i = 0; i < count; i++) {
            x += points[i * 2];
            y += points[i * 2 + 1];
        }
        return new float[] {x / count, y / count};
    }

    /** How far apart two colours are, summed over red, green and blue. */
    private static int distance(@ColorInt int a, @ColorInt int b) {
        return Math.abs(Color.red(a) - Color.red(b)) + Math.abs(Color.green(a) - Color.green(b))
                + Math.abs(Color.blue(a) - Color.blue(b));
    }

    /** A colour at its hue, saturated and bright enough to read as light; a grey stays grey. */
    @ColorInt
    private static int vivid(@ColorInt int color) {
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        if (hsv[1] < 0.06f) {
            return color;
        }
        hsv[1] = Math.max(hsv[1], 0.7f);
        hsv[2] = Math.max(hsv[2], 0.95f);
        return Color.HSVToColor(hsv);
    }

    /** A colour turned round the colour wheel. */
    @ColorInt
    private static int rotateHue(@ColorInt int color, float degrees) {
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        hsv[0] = (hsv[0] + degrees + 360f) % 360f;
        return Color.HSVToColor(Color.alpha(color), hsv);
    }

    /** Mixes one opaque colour into another. */
    @ColorInt
    private static int mix(@ColorInt int from, @ColorInt int to, float amount) {
        return Color.rgb(Math.round(lerp(Color.red(from), Color.red(to), amount)),
                Math.round(lerp(Color.green(from), Color.green(to), amount)),
                Math.round(lerp(Color.blue(from), Color.blue(to), amount)));
    }

    @ColorInt
    private static int withAlpha(@ColorInt int color, float alpha) {
        return (Math.round(255 * alpha) << 24) | (color & 0x00FFFFFF);
    }

    private static float lerp(float from, float to, float amount) {
        return from + (to - from) * amount;
    }

    private static float sq(float value) {
        return value * value;
    }

    private static float smoothstep(float from, float to, float value) {
        if (to <= from) {
            return value >= to ? 1f : 0f;
        }
        float t = Math.max(0f, Math.min(1f, (value - from) / (to - from)));
        return t * t * (3 - 2 * t);
    }

    private static float easeOut(float t) {
        float u = 1f - Math.max(0f, Math.min(1f, t));
        return 1f - u * u * u;
    }

    private static float easeInOut(float t) {
        t = Math.max(0f, Math.min(1f, t));
        return t < 0.5f ? 4 * t * t * t : 1f - (float) Math.pow(-2 * t + 2, 3) / 2f;
    }

    /** Eases out past 1 a little and back, as something thrown open does. */
    private static float easeOutBack(float t) {
        t = Math.max(0f, Math.min(1f, t));
        float c = 1.6f;
        float u = t - 1f;
        return 1f + (c + 1f) * u * u * u + c * u * u;
    }

    /**
     * A spring pulling from 0 to 1 over a span of 1: quick through the middle, a touch past the
     * end and back, and still by the end of the span.
     */
    private static float spring(float t) {
        if (t >= 1f) {
            return 1f;
        }
        if (t <= 0f) {
            return 0f;
        }
        double damping = 0.74;
        double frequency = 5.6;
        double damped = frequency * Math.sqrt(1 - damping * damping);
        double decay = Math.exp(-damping * frequency * t);
        float free = (float) (1 - decay * (Math.cos(damped * t)
                + damping * frequency / damped * Math.sin(damped * t)));
        // What's left of the swing is drawn in over the last quarter, so the span ends at rest
        // rather than snapping the last couple of percent.
        return lerp(free, 1f, smoothstep(0.75f, 1f, t));
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    /** The loop drawn so far, in the view's pixels, for a test to watch it grow. */
    @VisibleForTesting
    int getLoopPointCount() {
        return mLoopLength / 2;
    }

    /** Whether a loop is being drawn now, which is when the view draws one. */
    @VisibleForTesting
    boolean isDrawingLoop() {
        return mDrawingLoop;
    }

    /** Where the picture lands in the view, which the loop and the tint are drawn through. */
    @VisibleForTesting
    @NonNull
    Matrix getCanvasToView() {
        return new Matrix(mCanvasToView);
    }

    /** What the finger is doing, as far as the view shows it. */
    @VisibleForTesting
    @GestureState
    int getGestureState() {
        if (mGesture == GESTURE_FADING
                && gestureOpacity(AnimationUtils.currentAnimationTimeMillis()) <= 0f) {
            mGesture = GESTURE_NONE;
        }
        return mGesture;
    }

    /** Where showing the selection has got to. */
    @VisibleForTesting
    @ShowingState
    int getShowingState() {
        return showingState(AnimationUtils.currentAnimationTimeMillis());
    }

    /** The shown selection's outlines, in the picture's pixels; the biggest first. */
    @VisibleForTesting
    @NonNull
    float[][] getOutlines() {
        return mOutlines;
    }

    /**
     * How far the main outline has come from its loop or ring onto the object now: 1 once settled,
     * less while pulling tight or letting go.
     */
    @VisibleForTesting
    float getMorph() {
        long now = AnimationUtils.currentAnimationTimeMillis();
        int state = showingState(now);
        if (state == SHOWING_NOTHING) {
            return 0f;
        }
        if (state == SHOWING_CLEARING) {
            return morphAt(mClearedAt,
                    Math.min(1f, elapsed(now, mShowingTime, mShowingScale) / CLEAR_MILLIS));
        }
        return morphAt(elapsed(now, mShowingTime, mShowingScale), 0f);
    }

    /** The lifted loop, closed, in the picture's pixels. */
    @VisibleForTesting
    @NonNull
    float[] getClosedLoop() {
        return mClosed.clone();
    }

    /**
     * Blurs glows on the render thread, by recording each into nodes of its own: a tight glow and
     * a wide bloom per line, added to what's beneath as light. A frame that draws several lines
     * takes a pair of nodes for each, since a node shows only what it last recorded.
     */
    @RequiresApi(31)
    private static final class BlurredGlow {
        /** The tight glow of each line drawn this frame. */
        private final RenderNode[] mGlows;
        /** The wide bloom of each line drawn this frame. */
        private final RenderNode[] mBlooms;
        /** The next pair of nodes free this frame. */
        private int mNext;

        BlurredGlow(int lines, float glowRadius, float bloomRadius) {
            mGlows = new RenderNode[lines];
            mBlooms = new RenderNode[lines];
            Paint light = new Paint();
            light.setBlendMode(BlendMode.PLUS);
            RenderEffect glow = RenderEffect.createBlurEffect(glowRadius, glowRadius,
                    Shader.TileMode.DECAL);
            RenderEffect bloom = RenderEffect.createBlurEffect(bloomRadius, bloomRadius,
                    Shader.TileMode.DECAL);
            for (int i = 0; i < lines; i++) {
                mGlows[i] = new RenderNode("SelectionGlow");
                mGlows[i].setRenderEffect(glow);
                mGlows[i].setUseCompositingLayer(true, light);
                mBlooms[i] = new RenderNode("SelectionBloom");
                mBlooms[i].setRenderEffect(bloom);
                mBlooms[i].setUseCompositingLayer(true, light);
            }
        }

        /** Frees every node for a new frame. */
        void reset() {
            mNext = 0;
        }

        /** Whether a node pair is free for another line this frame. */
        boolean hasRoom() {
            return mNext < mGlows.length;
        }

        /** Starts recording a glow or bloom that fits in these bounds, in the view's pixels. */
        @NonNull
        Canvas begin(boolean bloom, @NonNull RectF bounds) {
            RenderNode node = bloom ? mBlooms[mNext] : mGlows[mNext];
            int left = (int) Math.floor(bounds.left);
            int top = (int) Math.floor(bounds.top);
            int right = (int) Math.ceil(bounds.right);
            int bottom = (int) Math.ceil(bounds.bottom);
            node.setPosition(left, top, right, bottom);
            RecordingCanvas canvas = node.beginRecording(right - left, bottom - top);
            canvas.translate(-left, -top);
            return canvas;
        }

        /** Ends the recording and draws it, blurred. */
        void end(boolean bloom, @NonNull Canvas canvas) {
            RenderNode node = bloom ? mBlooms[mNext] : mGlows[mNext];
            node.endRecording();
            canvas.drawRenderNode(node);
        }

        /** Moves on to the next pair of nodes. */
        void next() {
            mNext++;
        }
    }
}
