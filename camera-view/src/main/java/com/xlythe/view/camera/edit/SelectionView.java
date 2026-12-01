package com.xlythe.view.camera.edit;

import static com.xlythe.view.camera.ui.LightLine.COLOR_CYCLE_DP;
import static com.xlythe.view.camera.ui.LightLine.EDGE_DP;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_ALPHA;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_DP;
import static com.xlythe.view.camera.ui.LightLine.GLOW_ALPHA;
import static com.xlythe.view.camera.ui.LightLine.GLOW_DP;
import static com.xlythe.view.camera.ui.LightLine.STROKE_DP;
import static com.xlythe.view.camera.ui.LightLine.TAIL_ALPHA;
import static com.xlythe.view.camera.ui.Motion.BREATH_MILLIS;
import static com.xlythe.view.camera.ui.Motion.CLEAR_MILLIS;
import static com.xlythe.view.camera.ui.Motion.CLOSE_MILLIS;
import static com.xlythe.view.camera.ui.Motion.ENDED;
import static com.xlythe.view.camera.ui.Motion.FADE_MILLIS;
import static com.xlythe.view.camera.ui.Motion.FLOW_PER_SECOND;
import static com.xlythe.view.camera.ui.Motion.MORPH_MILLIS;
import static com.xlythe.view.camera.ui.Motion.REVEAL_MILLIS;
import static com.xlythe.view.camera.ui.Motion.RIPPLE_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SCRIM_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SHIMMER_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SWEEP_DELAY_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SWEEP_MILLIS;
import static com.xlythe.view.camera.ui.Motion.WAIT_TIMEOUT_MILLIS;
import static com.xlythe.view.camera.ui.Motion.easeInOut;
import static com.xlythe.view.camera.ui.Motion.easeOut;
import static com.xlythe.view.camera.ui.Motion.easeOutBack;
import static com.xlythe.view.camera.ui.Motion.elapsed;
import static com.xlythe.view.camera.ui.Motion.lerp;
import static com.xlythe.view.camera.ui.Motion.smoothstep;
import static com.xlythe.view.camera.ui.Motion.sq;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.AnimationUtils;

import androidx.annotation.ColorInt;
import androidx.annotation.IntDef;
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
    /** How many points the ring shown while a tap is worked out has. */
    private static final int RING_POINTS = 72;
    /** The most outlines drawn round a selection; a loop can take several objects. */
    private static final int MAX_OUTLINES = 6;
    /** Outlines smaller than this share of the biggest are specks, and are not drawn. */
    private static final float MIN_OUTLINE_SHARE = 0.02f;

    /** The radius of the ring shown while a tap is worked out, in dp. */
    private static final float RING_DP = 18f;
    /** How wide the ring's core is, in dp. */
    private static final float RING_STROKE_DP = 3f;
    /** The radius of the ring a selection set without a gesture grows out from, in dp. */
    private static final float SEED_DP = 10f;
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

    /** How white-hot a tap's ring flares as its object arrives, before it grows onto it. */
    private static final float TAP_FLASH = 1.2f;
    /** How long a ring takes to open out after a tap, in milliseconds. */
    private static final long RING_OPEN_MILLIS = 240;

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
            Haptics.found(SelectionView.this);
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

    /** Where the picture is in the view; reused every frame. */
    private final RectF mPictureBounds = new RectF();
    /** Maps the shown mask onto the view; reused every frame. */
    private final Matrix mMaskMatrix = new Matrix();
    /** A point mapped into the view; reused every frame. */
    private final float[] mPoint = new float[2];

    /** The colours, from the theme. */
    private final Palette mPalette;
    /** Draws every line of light: the loop, the ring and the outlines. */
    private final LightLine mLine;
    /** Dims everything but the object. */
    private final Scrim mScrim;
    /** Light passing through the object. */
    private final LightWash mWash;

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
    /** How far the dimming had come in when the reveal began, out of 1. */
    private float mScrimFrom;
    /** The outlines' bounds, in the picture's pixels, which the light sweeps across. */
    private final RectF mOutlineBounds = new RectF();

    /** Another line's points, in the view's pixels, while the cut-out path is built. */
    private final float[] mScratch = new float[LOOP_POINTS * 2];

    public SelectionView(@NonNull Context context) {
        this(context, null);
    }

    public SelectionView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        mDensity = getResources().getDisplayMetrics().density;
        mPalette = new Palette(context);
        mLine = new LightLine(context, mPalette);
        mScrim = new Scrim(context);
        mWash = new LightWash(mPalette);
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
        mPalette.setHighlight(color);
        mLine.paletteChanged();
        mWash.paletteChanged();
        invalidate();
    }

    /** The colour of the loop and of the glow round a selection. */
    @ColorInt
    public int getHighlightColor() {
        return mPalette.getHighlight();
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
        mLine.attach(this);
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
        mLine.beginFrame();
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
                mGestureScale = Motion.durationScale(getContext());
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
        mLine.ensureCapacity(index + 1);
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
        float[] stroke = Contour.resample(mLoop, count, false, LOOP_POINTS);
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
        float[] closed = Contour.resample(section, last - first + 1, true, LOOP_POINTS);
        Contour.smooth(closed, LOOP_POINTS, 3);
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
        mGestureScale = Motion.durationScale(getContext());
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
        mShowingScale = Motion.durationScale(getContext());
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
        List<float[]> found = Contour.trace(alpha, width, height, LOOP_POINTS,
                MIN_OUTLINE_SHARE, MAX_OUTLINES);
        float[][] outlines = found.toArray(new float[0][]);
        if (loop != null && outlines.length > 0) {
            outlines[0] = Contour.alignTo(loop, outlines[0]);
        }
        float[][] visibility = new float[outlines.length][];
        for (int k = 0; k < outlines.length; k++) {
            visibility[k] = Contour.visibility(outlines[k], width, height);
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
                mOutlines[0] = Contour.alignTo(mMorphFrom, mOutlines[0]);
                mOutlineVisibility[0] = Contour.visibility(mOutlines[0],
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
        mShowingScale = Motion.durationScale(getContext());
        mMain.removeCallbacks(mSettleTick);
        if (mOutlines.length > 0) {
            mMain.postDelayed(mSettleTick,
                    Math.round(Motion.ARRIVAL * MORPH_MILLIS * Math.max(0f, mShowingScale)));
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
        float morph = Motion.pull(t, letGo);
        float settle = easeInOut(Math.min(1f, t / MORPH_MILLIS));
        float spread = mFromTap ? easeOut(Math.min(1f, t / RIPPLE_MILLIS)) : 1f;
        float scrim = lerp(mScrimFrom, 1f, easeOut(Math.min(1f, t / SCRIM_MILLIS))) * visible;
        float flow = Motion.settlingFlow(mRevealFlow, t);
        float bloom = Motion.bloom(t);

        mPictureBounds.set(0, 0, mCanvasWidth, mCanvasHeight);
        mCanvasToView.mapRect(mPictureBounds);
        mMaskMatrix.setScale(1f / mMaskScaleX, 1f / mMaskScaleY);
        mMaskMatrix.postConcat(mCanvasToView);

        // The dimming, with the object cut out: along the outline while it moves, pulling tight
        // or letting go, then along the mask, whose edge is the model's own.
        Bitmap scrimMask = mShownScrim;
        if (scrim > 0.002f) {
            boolean pulling = mOutlines.length > 0 && (t < MORPH_MILLIS || clearing);
            if (pulling && mOutlines.length == 1) {
                morphPoints(morph, mScratch);
                mScrim.drawAround(canvas, mPictureBounds, mScratch, LOOP_POINTS, scrim);
            } else if (pulling) {
                Path holes = mScrim.holes();
                for (int k = 0; k < mOutlines.length; k++) {
                    if (k == 0) {
                        morphPoints(morph, mScratch);
                    } else {
                        mCanvasToView.mapPoints(mScratch, 0, mOutlines[k], 0,
                                mOutlines[k].length / 2);
                    }
                    Scrim.addPolygon(holes, mScratch, mOutlines[k].length / 2);
                }
                mScrim.drawAroundHoles(canvas, mPictureBounds, scrim);
            } else if (scrimMask != null) {
                mScrim.drawInverse(canvas, scrimMask, mMaskMatrix, scrim);
            } else {
                mScrim.drawAroundMask(canvas, mPictureBounds, mask, mMaskMatrix, scrim);
            }
        }

        // Light through the object: the front of the spread from a tap, then one sweep across.
        canvas.save();
        canvas.concat(mMaskMatrix);
        if (mFromTap && spread < 1f) {
            mWash.drawRing(canvas, mask, mOriginX, mOriginY, spread * mReach * 1.04f,
                    mMaskScaleX, mMaskScaleY, visible * (1f - spread * spread));
        }
        mWash.drawSweep(canvas, mask, mOutlineBounds, (t - SWEEP_DELAY_MILLIS) / SWEEP_MILLIS,
                48 * density / scaleOf(mCanvasToView), mMaskScaleX, mMaskScaleY, visible);
        canvas.restore();

        // The glow round each outline.
        for (int k = 0; k < mOutlines.length; k++) {
            float[] outline = mOutlines[k];
            float[] phases = mOutlinePhases[k];
            float[] shown = mOutlineVisibility[k];
            int count = outline.length / 2;
            float[] points = mLine.points();
            float[] widths = mLine.widths();
            float[] alphas = mLine.alphas();
            float[] heats = mLine.heats();
            float[] colours = mLine.phases();
            float core;
            float glowWidth;
            float glow;
            if (k == 0) {
                morphPoints(morph, points);
                for (int i = 0; i < count; i++) {
                    widths[i] = lerp(mMorphWidth[i], 1f, settle);
                    alphas[i] = lerp(mMorphAlpha[i], shown[i], settle) * visible;
                    heats[i] = lerp(mMorphHeat[i], 0f, settle) + 0.9f * bloom;
                    colours[i] = lerp(mMorphPhase[i], phases[i], settle) - flow;
                }
                core = lerp(mMorphCore, EDGE_DP, settle) * density;
                glowWidth = lerp(GLOW_DP, EDGE_GLOW_DP, settle) * density;
                glow = lerp(GLOW_ALPHA, EDGE_GLOW_ALPHA, settle) * (1f + 0.6f * bloom);
            } else {
                // Other objects the loop took light up as the first lands.
                mCanvasToView.mapPoints(points, 0, outline, 0, count);
                for (int i = 0; i < count; i++) {
                    widths[i] = 1f;
                    alphas[i] = settle * shown[i] * visible;
                    heats[i] = 0.9f * bloom;
                    colours[i] = phases[i] - flow;
                }
                core = EDGE_DP * density;
                glowWidth = EDGE_GLOW_DP * density;
                glow = EDGE_GLOW_ALPHA * (1f + 0.6f * bloom);
            }
            mLine.draw(canvas, count, true, 1f, core, glowWidth, Math.min(1f, glow));
        }

        if (state == SHOWING_REVEAL && t >= REVEAL_MILLIS) {
            mShowing = SHOWING_STILL;
        }
        return mShowingScale > 0 && (state == SHOWING_REVEAL || state == SHOWING_CLEARING);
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
        float[] points = mLine.points();
        float[] widths = mLine.widths();
        float[] alphas = mLine.alphas();
        float[] heats = mLine.heats();
        float[] colours = mLine.phases();
        if (mMark == MARK_STROKE) {
            if (!mDrawingLoop && gesture == GESTURE_TOUCHING) {
                return false;
            }
            int count = mLoopLength / 2;
            float length = mArc[count - 1];
            float cycle = COLOR_CYCLE_DP * density;
            System.arraycopy(mLoop, 0, points, 0, mLoopLength);
            for (int i = 0; i < count; i++) {
                float behind = length - mArc[i];
                widths[i] = strokeWidth(mArc[i], behind);
                alphas[i] = strokeAlpha(behind) * opacity;
                heats[i] = strokeHeat(behind);
                colours[i] = mArc[i] / cycle - flow;
            }
            mLine.draw(canvas, count, false, 0f, STROKE_DP * density, GLOW_DP * density,
                    GLOW_ALPHA);
            // A spark where the finger is.
            mLine.drawSpark(canvas, mLoop[mLoopLength - 2], mLoop[mLoopLength - 1],
                    STROKE_DP * density * 3.2f, opacity);
            return moving;
        }
        if (mMark == MARK_LOOP) {
            float closing = closing(now);
            float breath = moving
                    ? 0.82f + 0.18f * (float) Math.cos(2 * Math.PI * t / BREATH_MILLIS) : 1f;
            for (int i = 0; i < LOOP_POINTS; i++) {
                points[i * 2] = lerp(mStroke[i * 2], mClosed[i * 2], closing);
                points[i * 2 + 1] = lerp(mStroke[i * 2 + 1], mClosed[i * 2 + 1], closing);
                widths[i] = lerp(mStrokeWidth[i], 1f, closing);
                alphas[i] = lerp(mStrokeAlpha[i], 1f, closing) * opacity;
                heats[i] = loopHeat(i, t, closing);
                colours[i] = lerp(mStrokePhase[i], mClosedPhase[i], closing) - flow;
            }
            mCanvasToView.mapPoints(points, 0, points, 0, LOOP_POINTS);
            mLine.draw(canvas, LOOP_POINTS, true, closing, STROKE_DP * density,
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
                heats[i] = 1.2f * (float) Math.exp(-sq(along / 0.08f));
            }
        }
        float breath = moving
                ? 0.8f + 0.2f * (float) Math.cos(2 * Math.PI * t / BREATH_MILLIS) : 1f;
        mLine.draw(canvas, RING_POINTS, true, 1f, RING_STROKE_DP * density, GLOW_DP * density,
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
        float[] points = mLine.points();
        float[] widths = mLine.widths();
        float[] alphas = mLine.alphas();
        float[] heats = mLine.heats();
        float[] colours = mLine.phases();
        for (int i = 0; i < RING_POINTS; i++) {
            double angle = 2 * Math.PI * i / RING_POINTS - Math.PI / 2;
            points[i * 2] = x + radius * (float) Math.cos(angle);
            points[i * 2 + 1] = y + radius * (float) Math.sin(angle);
            widths[i] = 1f;
            alphas[i] = opacity;
            heats[i] = 0f;
            colours[i] = i / (float) RING_POINTS - flow;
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

    /** How far the dimming has come in now, out of 1, so a new reveal can start from it. */
    private float scrimNow(long now) {
        int state = showingState(now);
        if (state == SHOWING_NOTHING) {
            return 0f;
        }
        if (state == SHOWING_CLEARING) {
            float fade = 1f - Math.min(1f, elapsed(now, mShowingTime, mShowingScale)
                    / CLEAR_MILLIS);
            return lerp(mScrimFrom, 1f, easeOut(Math.min(1f, mClearedAt / SCRIM_MILLIS)))
                    * fade * fade;
        }
        float t = elapsed(now, mShowingTime, mShowingScale);
        return lerp(mScrimFrom, 1f, easeOut(Math.min(1f, t / SCRIM_MILLIS)));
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
            return Motion.pull(mClearedAt,
                    Math.min(1f, elapsed(now, mShowingTime, mShowingScale) / CLEAR_MILLIS));
        }
        return Motion.pull(elapsed(now, mShowingTime, mShowingScale), 0f);
    }

    /** The lifted loop, closed, in the picture's pixels. */
    @VisibleForTesting
    @NonNull
    float[] getClosedLoop() {
        return mClosed.clone();
    }
}
