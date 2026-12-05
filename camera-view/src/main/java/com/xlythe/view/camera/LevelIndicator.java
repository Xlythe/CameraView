package com.xlythe.view.camera;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

import androidx.annotation.ColorInt;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;

import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.Motion;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * The level {@link CameraView} draws over its preview: a thin instrument in the middle of the
 * preview, with two modes it fades between.
 *
 * <p><b>Upright,</b> in portrait or landscape: a thin ring, open at either side where two short
 * fixed marks run along the screen's horizontal. A longer line along the real horizon turns with
 * the phone and crosses the ring. Within a degree of level the line settles onto the marks and
 * eases from white into amber, and the phone ticks once.</p>
 *
 * <p>Inside the ring a ladder of dashes, three above the middle and three below, is the scale for
 * pitch, 10 degrees to the outermost. The dash nearest the camera's pitch lights in the guide
 * colour, above the middle as the camera points down, where the horizon is. Within a degree of
 * pointing level none does: a dash on the middle row, otherwise hidden, lights in the level
 * colour, over the horizon line. Pitch lights whatever the roll. Rolled past 10 degrees the whole
 * level fades with the roll, and is gone by 20.</p>
 *
 * <p><b>Top-down,</b> pointing at the floor or the ceiling: the same ring, a small target circle in
 * its middle, and a dot marking where straight down (or up) is. Within a degree of flat the dot
 * drops into the target and they light, with the same tick.</p>
 *
 * <p>Everything eases towards the sensor with critically damped springs, stepped on every frame,
 * and jumps straight to where it is heading when the system turns animation off. The springs
 * don't overshoot, as the library's pull does, since a line that swung past level would say it
 * was level when it isn't. It reads the rotation vector, or gravity where there is none, or the
 * accelerometer, and only while it is attached, shown and its window is visible.</p>
 *
 * <p>In the library's visual language it is chrome, like the grid: plain lines with no light of
 * their own, which fade in and out with the language's fade. Aligning is what it finds, so that
 * ticks with the language's one tick.</p>
 */
final class LevelIndicator extends View implements SensorEventListener {
    /**
     * How far from upright the screen may lean, towards or away, while the upright level shows:
     * the pitch the ladder spans.
     */
    static final float UPRIGHT_DEGREES = 10f;

    /** How far from portrait or landscape the phone may roll before the upright level fades. */
    static final float ROLL_FADE_START_DEGREES = 10f;

    /** How far it may roll before the upright level has faded out. */
    static final float ROLL_FADE_END_DEGREES = 20f;

    /**
     * How far from flat the phone may tilt, facing the floor or the ceiling, while the top-down
     * level shows.
     */
    static final float FLAT_DEGREES = 20f;

    /** How much further any of those limits must be crossed to leave a mode that shows. */
    static final float HYSTERESIS_DEGREES = 2f;

    /** Within this many degrees of level, or of flat, the level lights. */
    static final float LEVEL_DEGREES = 1f;

    /**
     * How much further than {@link #LEVEL_DEGREES} the phone must go to come apart again, so the
     * level never flickers, or ticks twice, at the threshold.
     */
    static final float LEVEL_HYSTERESIS_DEGREES = 0.5f;

    /** How much pitch each of the ladder's dashes stands for: 10 degrees to the outermost. */
    static final float PITCH_STEP_DEGREES = 10f / 3;

    /**
     * How far past the halfway point between two dashes the pitch must go, in dashes, before the
     * next one lights, so a hand between them doesn't make them flicker.
     */
    static final float DASH_HYSTERESIS = 0.15f;

    /**
     * How much of each gravity or accelerometer reading is taken, the rest being the readings
     * before. Those sensors shake with the hand; the rotation vector is already fused and smooth.
     */
    static final float SMOOTHING = 0.25f;

    /**
     * How fast the drawn level follows the phone and fades between modes: the natural frequency
     * of a critically damped spring, in radians a second. At 20 it is 90% of the way in a fifth
     * of a second.
     */
    static final float FOLLOW_RATE = 20f;

    /** How fast the level lights, and goes out, likewise; a little brisker. */
    static final float LIGHT_RATE = 26f;

    /** The step for the first frame of a run, when there is no frame before to measure from. */
    private static final float FIRST_FRAME_SECONDS = 1 / 60f;

    /** The longest step one frame takes, so a stalled frame eases rather than jumps. */
    private static final float MAX_FRAME_SECONDS = 0.05f;

    /** How often frames are stepped where there is no Choreographer, in milliseconds. */
    private static final long FALLBACK_FRAME_MILLIS = 16;

    /** Below this, a mode has faded out, and comes back where the phone is rather than easing. */
    private static final float FADED = 0.02f;

    /** The ring's radius, in dp: about a sixth of a phone's width across. */
    static final float RING_DP = 34f;

    /** Half the angle of each opening in the ring, where a fixed mark runs through it. */
    static final float RING_OPENING_DEGREES = 8f;

    /** How far the horizon line reaches either side of the middle, in dp: past the ring. */
    static final float HORIZON_DP = 48f;

    /** Where each fixed mark starts, from the middle, in dp: just inside the ring. */
    static final float MARK_START_DP = 29f;

    /** How far apart the ladder's dashes are, in dp. */
    static final float LADDER_STEP_DP = 5.7f;

    /** The ladder's dashes' lengths, in dp, from the middle outwards: wider further out. */
    static final float[] LADDER_DASH_DP = {7.6f, 14.5f, 23.6f};

    /** The length of the dash on the ladder's middle row, which lights when pointing level. */
    static final float MIDDLE_DASH_DP = 14.5f;

    /** The ladder's dashes either side of the middle. */
    private static final int DASHES = 3;

    /** No dash is lit: the level isn't upright. */
    static final int NO_DASH = Integer.MIN_VALUE;

    /** The small target circle's radius in the top-down level, in dp. */
    static final float TARGET_DP = 7f;

    /** The top-down level's dot's radius, in dp. */
    static final float DOT_DP = 3.5f;

    /** How far the dot sits from the middle for each degree from flat, in dp. */
    static final float OFFSET_DP_PER_DEGREE = 3.3f;

    /** The farthest the dot goes, in ring radii. */
    private static final float MAX_OFFSET_RINGS = 1.8f;

    /** How wide the horizon line is, in dp. */
    static final float LINE_DP = 1.5f;

    /** How wide the ring, the marks and the ladder are, in dp. */
    static final float THIN_DP = 1f;

    /** How wide a ladder dash grows as it lights in the guide colour, in dp. */
    static final float LIT_DASH_DP = 1.5f;

    /** How wide the middle dash is, in dp: enough to cover the horizon line it lies on. */
    static final float MIDDLE_DASH_WIDTH_DP = 1.75f;

    /** How strongly the ring shows, from 0 to 1: the faintest part, for context. */
    private static final float RING_ALPHA = 0.7f;

    /** How strongly the fixed marks show, from 0 to 1. */
    private static final float MARK_ALPHA = 0.8f;

    /** How strongly the ladder's dashes show, from 0 to 1. */
    private static final float LADDER_ALPHA = 0.75f;

    /** How far the shadow under the lines reaches beyond each side before it blurs, in dp. */
    private static final float SHADOW_SPREAD_DP = 0.75f;

    /** How far the shadow's blur softens it, in dp. */
    private static final float SHADOW_RADIUS_DP = 1.75f;

    /** How dark the shadow is where it is darkest, from 0 to 1: enough for a thin line. */
    private static final float SHADOW_STRENGTH = 0.55f;

    /**
     * The lines' colour while not level, unless the layout says: white, not the theme's
     * colorControlNormal, which is grey or half-white in many themes and muddy over a scene.
     */
    @ColorInt
    static final int DEFAULT_COLOR = Color.WHITE;

    /**
     * The level's colour once aligned, unless the layout says: amber, not the theme's accent.
     * Aligned is a status, and an accent can't carry it: a green one is lost beside the green
     * guide, a red one reads as an error, a blue one as information. Amber is also what the
     * phones' own camera levels light.
     */
    @ColorInt
    static final int DEFAULT_LEVEL_COLOR = 0xFFF7CD47;

    /** The colour of the dash nearest the camera's pitch, unless the layout says: lime green. */
    @ColorInt
    static final int DEFAULT_GUIDE_COLOR = 0xFFBCFD5A;

    /** Which level shows, if any. */
    @Retention(RetentionPolicy.SOURCE)
    @IntDef({MODE_NONE, MODE_UPRIGHT, MODE_TOP_DOWN})
    @interface Mode {}

    /** Neither: the phone is held at an angle that neither level helps with. */
    static final int MODE_NONE = 0;

    /** The ring, horizon and ladder, while the phone is nearly upright. */
    static final int MODE_UPRIGHT = 1;

    /** The ring, target and dot, while the phone points nearly straight down or up. */
    static final int MODE_TOP_DOWN = 2;

    /** Draws the lines. */
    private final Paint mLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Hides the level once it has faded out, unless the fade was cut short to show it again. */
    private final AnimatorListenerAdapter mHideWhenFaded = new AnimatorListenerAdapter() {
        /** Whether the fade now ending was cut short. */
        private boolean mCancelled;

        @Override
        public void onAnimationStart(Animator animation) {
            mCancelled = false;
        }

        @Override
        public void onAnimationCancel(Animator animation) {
            mCancelled = true;
        }

        @Override
        public void onAnimationEnd(Animator animation) {
            if (!mCancelled) {
                setVisibility(GONE);
            }
        }
    };

    /** Draws the soft shadow under the lines. */
    private final StrokeShadow mShadow;

    /** One part of the level at a time, rebuilt each frame. */
    private final Path mPath = new Path();

    /** The ring's bounds, for its arcs. Reused each frame. */
    private final RectF mRingBounds = new RectF();

    /** The part of the view the preview shows in, whose middle the level sits in. */
    private final RectF mArea = new RectF();

    /** Turns a rotation vector into a matrix. Reused for every reading. */
    private final float[] mRotation = new float[9];

    /** The first four values of a rotation vector, which every release takes. */
    private final float[] mQuaternion = new float[4];

    /** Up, in the device's own axes, as last read; all zero before the first reading. */
    private final float[] mUp = new float[3];

    /** Reads the sensors; null where there is no sensor service. */
    @Nullable
    private final SensorManager mSensorManager;

    /** The sensor read, or null on a device with none that says where up is. */
    @Nullable
    private final Sensor mSensor;

    /** Whether readings are smoothed here: those from gravity or the accelerometer. */
    private final boolean mSmoothed;

    /** The drawn roll of the horizon line from the fixed marks, in degrees clockwise. */
    private final Spring mRoll = new Spring(FOLLOW_RATE, 0.01f);

    /** How far the upright level's horizon line has lit, from 0 to 1. */
    private final Spring mRollLit = new Spring(LIGHT_RATE, 0.001f);

    /** How much the upright level shows, from 0 to 1, before its fade with the roll. */
    private final Spring mUprightAlpha = new Spring(FOLLOW_RATE, 0.001f);

    /** Where the dot is drawn across the view, in degrees from flat. */
    private final Spring mOffsetX = new Spring(FOLLOW_RATE, 0.01f);

    /** Where the dot is drawn down the view, in degrees from flat. */
    private final Spring mOffsetY = new Spring(FOLLOW_RATE, 0.01f);

    /** How far the top-down level has lit, from 0 to 1. */
    private final Spring mFlatLit = new Spring(LIGHT_RATE, 0.001f);

    /** How much the top-down level shows, from 0 to 1. */
    private final Spring mTopDownAlpha = new Spring(FOLLOW_RATE, 0.001f);

    /**
     * How far each of the ladder's dashes has lit, from 0 to 1, from the top: the three above the
     * middle, the middle one, and the three below.
     */
    private final Spring[] mDashLit = new Spring[2 * DASHES + 1];

    /** Every spring, to step them together. */
    private final Spring[] mSprings;

    /** Steps the springs where there is no Choreographer, before API 16. */
    private final Runnable mFallbackFrame =
            () -> onFrame(SystemClock.uptimeMillis() * 1_000_000L);

    /** {@link #RING_DP} in pixels. */
    private final float mRing;

    /** {@link #HORIZON_DP} in pixels. */
    private final float mHorizon;

    /** {@link #MARK_START_DP} in pixels. */
    private final float mMarkStart;

    /** {@link #LADDER_STEP_DP} in pixels. */
    private final float mLadderStep;

    /** {@link #LADDER_DASH_DP} in pixels. */
    private final float[] mLadderDashes = new float[LADDER_DASH_DP.length];

    /** {@link #MIDDLE_DASH_DP} in pixels. */
    private final float mMiddleDash;

    /** {@link #TARGET_DP} in pixels. */
    private final float mTarget;

    /** {@link #DOT_DP} in pixels. */
    private final float mDot;

    /** {@link #OFFSET_DP_PER_DEGREE} in pixels. */
    private final float mOffsetPerDegree;

    /** {@link #LINE_DP} in pixels. */
    private final float mLineWidth;

    /** {@link #LIT_DASH_DP} in pixels. */
    private final float mLitDashWidth;

    /** {@link #THIN_DP} in pixels. */
    private final float mThinWidth;

    /** {@link #MIDDLE_DASH_WIDTH_DP} in pixels. */
    private final float mMiddleDashWidth;

    /** Steps the springs on each frame from API 16; null until the first frame is asked for. */
    @Nullable
    private FrameTicker mFrameTicker;

    /** The colour of the lines while not level. */
    @ColorInt
    private int mColor;

    /** The colour of the horizon line once level, and of the middle dash once pointing level. */
    @ColorInt
    private int mLevelColor;

    /** The colour of the dash nearest the camera's pitch. */
    @ColorInt
    private int mGuideColor = DEFAULT_GUIDE_COLOR;

    /** Whether the sensor is being read. */
    private boolean mListening;

    /** Whether the window the level is in is visible, as it last said. */
    private boolean mWindowVisible;

    /** Whether the system animates; when it doesn't, the level jumps to where it is heading. */
    private boolean mAnimate;

    /** Which level shows. */
    @Mode
    private int mMode = MODE_NONE;

    /** Whether the phone is level (upright) or flat (top-down), with the hysteresis applied. */
    private boolean mLevel;

    /** Whether the camera points level, neither up nor down, with the hysteresis applied. */
    private boolean mPitchLevel;

    /**
     * The dash that is lit, counted from the middle, negative above it: 0 for the middle, when
     * pointing level, or {@link #NO_DASH}.
     */
    private int mLitDash = NO_DASH;

    /** Where the horizon runs across the view, in degrees clockwise from the view's horizontal. */
    private float mHorizonDegrees;

    /** The quarter turn of the view's horizontal the horizon is nearest, in degrees. */
    private float mReferenceDegrees;

    /** The camera's pitch from level, in degrees, positive pointing down. */
    private float mPitchDegrees;

    /** The quarter turn the level is drawn along; it holds while the upright level fades. */
    private float mDrawnReferenceDegrees;

    /** Whether a frame is asked for and not yet run. */
    private boolean mFrameScheduled;

    /** When the last frame ran, in nanoseconds, or 0 when the springs are at rest. */
    private long mLastFrameNanos;

    LevelIndicator(@NonNull Context context) {
        super(context);
        mRing = dp(RING_DP);
        mHorizon = dp(HORIZON_DP);
        mMarkStart = dp(MARK_START_DP);
        mLadderStep = dp(LADDER_STEP_DP);
        for (int i = 0; i < LADDER_DASH_DP.length; i++) {
            mLadderDashes[i] = dp(LADDER_DASH_DP[i]);
        }
        mMiddleDash = dp(MIDDLE_DASH_DP);
        mTarget = dp(TARGET_DP);
        mDot = dp(DOT_DP);
        mOffsetPerDegree = dp(OFFSET_DP_PER_DEGREE);
        mLineWidth = dp(LINE_DP);
        mLitDashWidth = dp(LIT_DASH_DP);
        mThinWidth = dp(THIN_DP);
        mMiddleDashWidth = dp(MIDDLE_DASH_WIDTH_DP);
        Spring[] others = {mRoll, mRollLit, mUprightAlpha, mOffsetX, mOffsetY, mFlatLit,
                mTopDownAlpha};
        mSprings = new Spring[others.length + mDashLit.length];
        System.arraycopy(others, 0, mSprings, 0, others.length);
        for (int i = 0; i < mDashLit.length; i++) {
            mDashLit[i] = new Spring(LIGHT_RATE, 0.001f);
            mSprings[others.length + i] = mDashLit[i];
        }
        mShadow = new StrokeShadow(dp(SHADOW_SPREAD_DP), dp(SHADOW_RADIUS_DP), SHADOW_STRENGTH);
        mLinePaint.setStyle(Paint.Style.STROKE);
        mLinePaint.setStrokeCap(Paint.Cap.ROUND);
        mLinePaint.setStrokeJoin(Paint.Join.ROUND);
        setColors(DEFAULT_COLOR, DEFAULT_LEVEL_COLOR);
        mSensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        mSensor = chooseSensor(mSensorManager);
        mSmoothed = mSensor != null && mSensor.getType() != Sensor.TYPE_ROTATION_VECTOR;
        mAnimate = animationsEnabled();
    }

    /** The best sensor there is for where up is, or null. */
    @Nullable
    private static Sensor chooseSensor(@Nullable SensorManager sensors) {
        if (sensors == null) {
            return null;
        }
        for (int type : new int[] {Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GRAVITY,
                Sensor.TYPE_ACCELEROMETER}) {
            Sensor sensor = sensors.getDefaultSensor(type);
            if (sensor != null) {
                return sensor;
            }
        }
        return null;
    }

    /**
     * Shows or hides the level, fading it with the language's fade. The system's animator duration
     * scale sets its pace, so with animations off it is shown or gone at once.
     */
    @UiThread
    void setShown(boolean shown) {
        animate().cancel();
        if (shown) {
            if (getVisibility() != VISIBLE) {
                setAlpha(0f);
                setVisibility(VISIBLE);
            }
            animate().alpha(1f).setDuration(Motion.FADE_MILLIS).setListener(null).start();
        } else if (getVisibility() == VISIBLE) {
            animate().alpha(0f).setDuration(Motion.FADE_MILLIS).setListener(mHideWhenFaded)
                    .start();
        }
    }

    /** Sets the lines' colour while not level, and while level. */
    @UiThread
    void setColors(@ColorInt int color, @ColorInt int levelColor) {
        mColor = color;
        mLevelColor = levelColor;
        invalidate();
    }

    @ColorInt
    int getColor() {
        return mColor;
    }

    @ColorInt
    int getLevelColor() {
        return mLevelColor;
    }

    /** Sets the colour of the dash nearest the camera's pitch. */
    @UiThread
    void setGuideColor(@ColorInt int color) {
        mGuideColor = color;
        invalidate();
    }

    @ColorInt
    int getGuideColor() {
        return mGuideColor;
    }

    /** Sets where the preview shows in this view, so the level sits in its middle. */
    @UiThread
    void setArea(float left, float top, float right, float bottom) {
        mArea.set(left, top, right, bottom);
        invalidate();
    }

    // ---------- Reading the sensor ----------

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mWindowVisible = getWindowVisibility() == VISIBLE;
        updateListening();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        mWindowVisible = false;
        updateListening();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        mWindowVisible = visibility == VISIBLE;
        updateListening();
    }

    @Override
    protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        updateListening();
    }

    /**
     * Reads the sensor while the level can be seen: attached, shown, and in a window that is
     * visible. A stopped activity's views stay attached, and reading on would drain the battery
     * for a level nobody sees.
     */
    @UiThread
    private void updateListening() {
        boolean listen = mSensorManager != null && mSensor != null && isAttachedToWindowCompat()
                && mWindowVisible && isShown();
        if (listen == mListening) {
            return;
        }
        mListening = listen;
        if (listen) {
            // The user may have changed the animator duration scale while away.
            mAnimate = animationsEnabled();
            mSensorManager.registerListener(this, mSensor, SensorManager.SENSOR_DELAY_GAME);
        } else {
            mSensorManager.unregisterListener(this);
            // A reading from before is stale by the time it is shown again, so it starts afresh.
            mUp[0] = mUp[1] = mUp[2] = 0;
            mMode = MODE_NONE;
            mLevel = false;
            mPitchLevel = false;
            mLitDash = NO_DASH;
            mUprightAlpha.jumpTo(0);
            mTopDownAlpha.jumpTo(0);
            stopFrames();
            invalidate();
        }
    }

    private boolean isAttachedToWindowCompat() {
        return getWindowToken() != null;
    }

    /** Whether the sensor is being read, for tests. */
    @VisibleForTesting
    boolean isListening() {
        return mListening;
    }

    @Override
    public void onSensorChanged(@NonNull SensorEvent event) {
        float[] values = event.values;
        if (event.sensor.getType() == Sensor.TYPE_ROTATION_VECTOR) {
            // Some releases refuse more than the four values every release understands.
            System.arraycopy(values, 0, mQuaternion, 0, Math.min(values.length, 4));
            SensorManager.getRotationMatrixFromVector(mRotation, mQuaternion);
            // The matrix turns the device's axes into the world's, so its last row is the
            // world's up in the device's axes.
            onUp(mRotation[6], mRotation[7], mRotation[8]);
        } else {
            onUp(values[0], values[1], values[2]);
        }
    }

    @Override
    public void onAccuracyChanged(@NonNull Sensor sensor, int accuracy) {}

    /**
     * Takes a reading of up, in the device's own axes - x to the right of its natural
     * orientation, y to its top and z out of the screen - and works out which level shows and
     * what it should draw.
     */
    @VisibleForTesting
    @UiThread
    void onUp(float x, float y, float z) {
        float length = (float) Math.sqrt(x * x + y * y + z * z);
        if (length == 0) {
            return;
        }
        x /= length;
        y /= length;
        z /= length;
        if (!mSmoothed || (mUp[0] == 0 && mUp[1] == 0 && mUp[2] == 0)) {
            mUp[0] = x;
            mUp[1] = y;
            mUp[2] = z;
        } else {
            mUp[0] += (x - mUp[0]) * SMOOTHING;
            mUp[1] += (y - mUp[1]) * SMOOTHING;
            mUp[2] += (z - mUp[2]) * SMOOTHING;
        }
        update(mUp[0], mUp[1], mUp[2], displayRotationDegrees());
    }

    /**
     * Works out from up, in the device's axes, which level shows on a view turned a number of
     * degrees from the device's natural orientation, whether the phone is level or flat, and
     * where everything is heading.
     */
    @VisibleForTesting
    @UiThread
    void update(float x, float y, float z, int displayDegrees) {
        float inPlane = (float) Math.sqrt(x * x + y * y);
        if (inPlane == 0 && z == 0) {
            return;
        }
        // The camera's pitch: none when up lies in the screen's plane, positive when up leans
        // out of the screen, which points the camera, on the back, down; 90 degrees flat on a
        // table. Its complement is how far the phone is from flat.
        float pitch = (float) Math.toDegrees(Math.atan2(z, inPlane));
        float lean = Math.abs(pitch);
        float tilt = 90f - lean;
        // The horizon runs at right angles to up. In the screen's coordinates, which run down
        // rather than up, that is this many degrees clockwise from across, in the natural
        // orientation; the view is turned on from there by the display's rotation.
        float horizon = within180((float) Math.toDegrees(Math.atan2(x, y)) - displayDegrees);
        float reference = Math.round(horizon / 90f) * 90f;
        float roll = horizon - reference;
        mHorizonDegrees = horizon;
        mReferenceDegrees = reference;
        mPitchDegrees = pitch;

        @Mode int mode = chooseMode(inPlane, lean, tilt);
        boolean entering = mode != mMode;
        float levelLimit = LEVEL_DEGREES + (mLevel && !entering ? LEVEL_HYSTERESIS_DEGREES : 0);
        boolean level = mode == MODE_UPRIGHT ? Math.abs(roll) < levelLimit
                : mode == MODE_TOP_DOWN && tilt < levelLimit;
        // An arrival, not a level that appears already level, nor one wobbling at the edge.
        if (level && !mLevel && !entering) {
            tick();
        }
        mMode = mode;
        mLevel = level;

        switch (mode) {
            case MODE_UPRIGHT:
                mPitchLevel = Math.abs(pitch) < LEVEL_DEGREES
                        + (mPitchLevel && !entering ? LEVEL_HYSTERESIS_DEGREES : 0);
                mLitDash = mPitchLevel ? 0 : nearestDash(pitch, entering);
                boolean turned = reference != mDrawnReferenceDegrees;
                mDrawnReferenceDegrees = reference;
                mRoll.setTarget(level ? 0 : roll);
                mRollLit.setTarget(level ? 1 : 0);
                for (int i = 0; i < mDashLit.length; i++) {
                    mDashLit[i].setTarget(i - DASHES == mLitDash ? 1 : 0);
                }
                if (turned || (entering && mUprightAlpha.getValue() < FADED)) {
                    // Back after fading out, or turned between portrait and landscape where it
                    // has faded with the roll, it starts where the phone is, not where it was.
                    mRoll.jumpTo(mRoll.getTarget());
                    mRollLit.jumpTo(mRollLit.getTarget());
                    for (Spring dash : mDashLit) {
                        dash.jumpTo(dash.getTarget());
                    }
                }
                if (entering && mUprightAlpha.getValue() < FADED) {
                    mUprightAlpha.jumpTo(0);
                }
                mUprightAlpha.setTarget(1);
                mTopDownAlpha.setTarget(0);
                break;
            case MODE_TOP_DOWN:
                mLitDash = NO_DASH;
                setDotTarget(x, y, z, inPlane, tilt, displayDegrees, level);
                mFlatLit.setTarget(level ? 1 : 0);
                if (entering && mTopDownAlpha.getValue() < FADED) {
                    mOffsetX.jumpTo(mOffsetX.getTarget());
                    mOffsetY.jumpTo(mOffsetY.getTarget());
                    mFlatLit.jumpTo(mFlatLit.getTarget());
                }
                mTopDownAlpha.setTarget(1);
                mUprightAlpha.setTarget(0);
                break;
            case MODE_NONE:
            default:
                mLitDash = NO_DASH;
                // Each fades out where it was.
                mUprightAlpha.setTarget(0);
                mTopDownAlpha.setTarget(0);
                break;
        }
        animateToTargets();
    }

    /**
     * The dash nearest a pitch that isn't level, counted from the middle, negative above it: where
     * the horizon is, above the middle as the camera points down. The one lit holds on until the
     * pitch is a little past halfway to the next, and the outermost stands for anything beyond.
     */
    private int nearestDash(float pitch, boolean entering) {
        float dashes = -pitch / PITCH_STEP_DEGREES;
        int nearest = Math.round(dashes);
        if (!entering && mLitDash != NO_DASH && mLitDash != 0
                && Math.abs(dashes - mLitDash) < 0.5f + DASH_HYSTERESIS) {
            nearest = mLitDash;
        }
        if (nearest == 0) {
            // Not level, but nearer the middle than the first dash: the first dash, that side.
            nearest = dashes < 0 ? -1 : 1;
        }
        return Math.max(-DASHES, Math.min(DASHES, nearest));
    }

    /**
     * Which level the phone is held for, holding on to the one showing within the margins. How
     * far it rolls doesn't decide: the upright level fades with the roll instead.
     */
    @Mode
    private int chooseMode(float inPlane, float lean, float tilt) {
        float upright = mMode == MODE_UPRIGHT ? HYSTERESIS_DEGREES : 0;
        if (inPlane > 0 && lean <= UPRIGHT_DEGREES + upright) {
            return MODE_UPRIGHT;
        }
        float flat = mMode == MODE_TOP_DOWN ? HYSTERESIS_DEGREES : 0;
        return tilt <= FLAT_DEGREES + flat ? MODE_TOP_DOWN : MODE_NONE;
    }

    /**
     * Aims the dot at where straight down is - or straight up, when the phone faces the ceiling
     * - as seen through the back camera, so it moves with the scene as the phone tilts: raise the
     * phone's top and it slides towards the bottom of the screen.
     */
    private void setDotTarget(float x, float y, float z, float inPlane, float tilt,
            int displayDegrees, boolean flat) {
        float across = 0;
        float down = 0;
        if (!flat && inPlane > 0) {
            float away = (z >= 0 ? -tilt : tilt) / inPlane;
            // In the natural orientation's screen coordinates, which run down, not up.
            float naturalAcross = x * away;
            float naturalDown = -y * away;
            switch (displayDegrees) {
                case 90:
                    across = naturalDown;
                    down = -naturalAcross;
                    break;
                case 180:
                    across = -naturalAcross;
                    down = -naturalDown;
                    break;
                case 270:
                    across = -naturalDown;
                    down = naturalAcross;
                    break;
                default:
                    across = naturalAcross;
                    down = naturalDown;
                    break;
            }
        }
        mOffsetX.setTarget(across);
        mOffsetY.setTarget(down);
    }

    /** The language's one tick, through the view so the user's touch feedback setting decides. */
    private void tick() {
        Haptics.found(this);
    }

    /** How much the upright level shows at a roll from level, from 0 to 1: its fade. */
    @VisibleForTesting
    static float rollFade(float rollDegrees) {
        float past = (Math.abs(rollDegrees) - ROLL_FADE_START_DEGREES)
                / (ROLL_FADE_END_DEGREES - ROLL_FADE_START_DEGREES);
        if (past <= 0) {
            return 1;
        }
        if (past >= 1) {
            return 0;
        }
        // Eased at both ends, so it starts and finishes fading without a visible edge.
        return 1 - past * past * (3 - 2 * past);
    }

    /** Whether the upright level shows, for tests: upright, if perhaps faded with the roll. */
    @VisibleForTesting
    boolean isLevelShown() {
        return mMode == MODE_UPRIGHT;
    }

    /** Whether the top-down level shows, for tests. */
    @VisibleForTesting
    boolean isTopDown() {
        return mMode == MODE_TOP_DOWN;
    }

    /** Whether the phone is level, or flat in top-down, with the hysteresis, for tests. */
    @VisibleForTesting
    boolean isLevel() {
        return mLevel;
    }

    /** Whether the camera points level, neither up nor down, for tests. */
    @VisibleForTesting
    boolean isPitchLevel() {
        return mPitchLevel;
    }

    /** Where the horizon runs across the view, in degrees clockwise, for tests. */
    @VisibleForTesting
    float getHorizonDegrees() {
        return mHorizonDegrees;
    }

    /** The view's horizontal or vertical the horizon is measured against, for tests. */
    @VisibleForTesting
    float getReferenceDegrees() {
        return mReferenceDegrees;
    }

    /** The camera's pitch, in degrees, positive pointing down, for tests. */
    @VisibleForTesting
    float getPitchDegrees() {
        return mPitchDegrees;
    }

    /** The drawn roll of the horizon line from the marks, in degrees, for tests. */
    @VisibleForTesting
    float getDrawnRollDegrees() {
        return mRoll.getValue();
    }

    /**
     * The ladder's lit dash, counted from the middle, negative above it: 0 for the middle, or
     * {@link #NO_DASH}, for tests.
     */
    @VisibleForTesting
    int getLitDash() {
        return mLitDash;
    }

    /** How far a dash, counted from the middle, has lit, from 0 to 1, for tests. */
    @VisibleForTesting
    float getDashLit(int dash) {
        return mDashLit[dash + DASHES].getValue();
    }

    /** How far the upright level's horizon line has lit, from 0 to 1, for tests. */
    @VisibleForTesting
    float getRollLit() {
        return mRollLit.getValue();
    }

    /** How far the top-down level has lit, from 0 to 1, for tests. */
    @VisibleForTesting
    float getFlatLit() {
        return mFlatLit.getValue();
    }

    /** How much the upright level shows, with its fade, from 0 to 1, for tests. */
    @VisibleForTesting
    float getUprightAlpha() {
        return clamp(mUprightAlpha.getValue()) * rollFade(mRoll.getValue());
    }

    /** How much the top-down level shows, from 0 to 1, for tests. */
    @VisibleForTesting
    float getTopDownAlpha() {
        return clamp(mTopDownAlpha.getValue());
    }

    /** Where the dot is drawn across the view, in degrees from flat, for tests. */
    @VisibleForTesting
    float getDotAcrossDegrees() {
        return mOffsetX.getValue();
    }

    /** Where the dot is drawn down the view, in degrees from flat, for tests. */
    @VisibleForTesting
    float getDotDownDegrees() {
        return mOffsetY.getValue();
    }

    private static float within180(float degrees) {
        degrees %= 360f;
        if (degrees > 180f) {
            degrees -= 360f;
        } else if (degrees <= -180f) {
            degrees += 360f;
        }
        return degrees;
    }

    /** How far the display is turned from the device's natural orientation, in degrees. */
    private int displayRotationDegrees() {
        Display display;
        if (Build.VERSION.SDK_INT >= 17) {
            display = getDisplay();
        } else {
            WindowManager windows =
                    (WindowManager) getContext().getSystemService(Context.WINDOW_SERVICE);
            display = windows == null ? null : windows.getDefaultDisplay();
        }
        if (display == null) {
            return 0;
        }
        switch (display.getRotation()) {
            case Surface.ROTATION_90:
                return 90;
            case Surface.ROTATION_180:
                return 180;
            case Surface.ROTATION_270:
                return 270;
            case Surface.ROTATION_0:
            default:
                return 0;
        }
    }

    // ---------- Motion ----------

    /**
     * Whether the system animates. Developer options' animator duration scale, and some
     * accessibility settings, set it to 0, and then the level shows only where it ends up.
     */
    private boolean animationsEnabled() {
        if (Build.VERSION.SDK_INT >= 26) {
            return ValueAnimator.areAnimatorsEnabled();
        }
        if (Build.VERSION.SDK_INT >= 17) {
            return Settings.Global.getFloat(getContext().getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f;
        }
        return true;
    }

    /** Eases towards the targets over the frames to come, or jumps there without animation. */
    @UiThread
    private void animateToTargets() {
        if (!mAnimate) {
            for (Spring spring : mSprings) {
                spring.jumpTo(spring.getTarget());
            }
            invalidate();
            return;
        }
        if (mFrameScheduled) {
            return;
        }
        mFrameScheduled = true;
        if (Build.VERSION.SDK_INT >= 16) {
            if (mFrameTicker == null) {
                mFrameTicker = new FrameTicker(this);
            }
            mFrameTicker.post();
        } else {
            postDelayed(mFallbackFrame, FALLBACK_FRAME_MILLIS);
        }
    }

    /** Stops stepping the springs, as the level stops being seen. */
    @UiThread
    private void stopFrames() {
        if (mFrameScheduled) {
            if (Build.VERSION.SDK_INT >= 16 && mFrameTicker != null) {
                mFrameTicker.cancel();
            } else {
                removeCallbacks(mFallbackFrame);
            }
        }
        mFrameScheduled = false;
        mLastFrameNanos = 0;
    }

    /** Steps every spring on to this frame, and asks for another while any still moves. */
    @VisibleForTesting
    @UiThread
    void onFrame(long frameTimeNanos) {
        mFrameScheduled = false;
        float seconds = mLastFrameNanos == 0 ? FIRST_FRAME_SECONDS
                : Math.max(0, Math.min(MAX_FRAME_SECONDS,
                        (frameTimeNanos - mLastFrameNanos) / 1e9f));
        mLastFrameNanos = frameTimeNanos;
        boolean moving = false;
        for (Spring spring : mSprings) {
            moving |= spring.step(seconds);
        }
        invalidate();
        if (moving) {
            animateToTargets();
        } else {
            mLastFrameNanos = 0;
        }
    }

    /**
     * A critically damped spring: a value that eases to its target as quickly as it can without
     * overshooting, and carries its speed when the target moves, so a level following a hand
     * glides rather than stepping at the sensor's rate.
     */
    private static final class Spring {
        /** Its natural frequency, in radians a second: the higher, the sooner it settles. */
        private final float mRate;

        /** How near its target, and how slow, it must be to come to rest there. */
        private final float mPrecision;

        /** Where it is. */
        private float mValue;

        /** How fast it moves, in its units a second. */
        private float mVelocity;

        /** Where it is heading. */
        private float mTarget;

        Spring(float rate, float precision) {
            mRate = rate;
            mPrecision = precision;
        }

        float getValue() {
            return mValue;
        }

        float getTarget() {
            return mTarget;
        }

        void setTarget(float target) {
            mTarget = target;
        }

        /** Puts it somewhere, at rest. */
        void jumpTo(float value) {
            mValue = value;
            mVelocity = 0;
        }

        /**
         * Moves it on by some seconds, by the exact solution for a still target, so a long frame
         * can't make it overshoot.
         *
         * @return whether it is still moving
         */
        boolean step(float seconds) {
            float offset = mValue - mTarget;
            float decay = (float) Math.exp(-mRate * seconds);
            float drift = mVelocity + mRate * offset;
            offset = (offset + drift * seconds) * decay;
            mVelocity = (mVelocity - mRate * drift * seconds) * decay;
            mValue = mTarget + offset;
            if (Math.abs(offset) < mPrecision && Math.abs(mVelocity) < mPrecision * mRate) {
                jumpTo(mTarget);
                return false;
            }
            return true;
        }
    }

    /** Steps the level on each of the Choreographer's frames. */
    @RequiresApi(16)
    private static final class FrameTicker implements Choreographer.FrameCallback {
        /** The level it steps. */
        private final LevelIndicator mLevel;

        FrameTicker(@NonNull LevelIndicator level) {
            mLevel = level;
        }

        void post() {
            Choreographer.getInstance().postFrameCallback(this);
        }

        void cancel() {
            Choreographer.getInstance().removeFrameCallback(this);
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            mLevel.onFrame(frameTimeNanos);
        }
    }

    // ---------- Drawing ----------

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        float upright = getUprightAlpha();
        float topDown = getTopDownAlpha();
        if (upright == 0 && topDown == 0) {
            return;
        }
        float left = mArea.isEmpty() ? 0 : mArea.left;
        float top = mArea.isEmpty() ? 0 : mArea.top;
        float width = mArea.isEmpty() ? getWidth() : mArea.width();
        float height = mArea.isEmpty() ? getHeight() : mArea.height();
        float centerX = left + width / 2f;
        float centerY = top + height / 2f;
        float reference = mDrawnReferenceDegrees;
        float rollLit = clamp(mRollLit.getValue());
        float flatLit = clamp(mFlatLit.getValue());

        // The ring both modes share, lit only as the top-down level lights.
        float ringAlpha = Math.min(1, upright + topDown);
        float ringLit = topDown == 0 ? 0 : flatLit * topDown / (upright + topDown);
        mPath.rewind();
        mRingBounds.set(centerX - mRing, centerY - mRing, centerX + mRing, centerY + mRing);
        float sweep = 180 - 2 * RING_OPENING_DEGREES;
        mPath.arcTo(mRingBounds, reference + RING_OPENING_DEGREES, sweep, true);
        mPath.arcTo(mRingBounds, reference + 180 + RING_OPENING_DEGREES, sweep, true);
        draw(canvas, mThinWidth, mix(mColor, mLevelColor, ringLit), RING_ALPHA * ringAlpha);

        if (upright > 0) {
            drawUpright(canvas, centerX, centerY, reference, upright, rollLit);
        }
        if (topDown > 0) {
            drawTopDown(canvas, centerX, centerY, topDown, flatLit);
        }
    }

    /**
     * The fixed marks, the ladder, the horizon line over them, and the ladder's lit dashes, all
     * along the quarter turn the phone is held nearest.
     */
    private void drawUpright(@NonNull Canvas canvas, float centerX, float centerY,
            float reference, float alpha, float lit) {
        int color = mix(mColor, mLevelColor, lit);

        mPath.rewind();
        addLine(centerX, centerY, reference, -mHorizon, -mMarkStart, 0);
        addLine(centerX, centerY, reference, mMarkStart, mHorizon, 0);
        draw(canvas, mThinWidth, color, MARK_ALPHA * alpha);

        mPath.rewind();
        for (int i = 1; i <= DASHES; i++) {
            addDash(centerX, centerY, reference, i);
            addDash(centerX, centerY, reference, -i);
        }
        draw(canvas, mThinWidth, mColor, LADDER_ALPHA * alpha);
        for (int i = 1; i <= DASHES; i++) {
            drawGuideDash(canvas, centerX, centerY, reference, -i, alpha);
            drawGuideDash(canvas, centerX, centerY, reference, i, alpha);
        }

        mPath.rewind();
        addLine(centerX, centerY, reference + mRoll.getValue(), -mHorizon, mHorizon, 0);
        draw(canvas, mLineWidth, color, alpha);

        float middle = clamp(mDashLit[DASHES].getValue());
        if (middle > 0) {
            // On the middle row, over the horizon line, so it shows however far the phone rolls.
            mPath.rewind();
            addLine(centerX, centerY, reference, -mMiddleDash / 2, mMiddleDash / 2, 0);
            draw(canvas, mMiddleDashWidth, mLevelColor, middle * alpha);
        }
    }

    /** Draws a dash lit as far as it has lit in the guide colour, over the faint one. */
    private void drawGuideDash(@NonNull Canvas canvas, float centerX, float centerY,
            float reference, int dash, float alpha) {
        float lit = clamp(mDashLit[dash + DASHES].getValue());
        if (lit == 0) {
            return;
        }
        mPath.rewind();
        addDash(centerX, centerY, reference, dash);
        draw(canvas, mThinWidth + (mLitDashWidth - mThinWidth) * lit, mGuideColor, lit * alpha);
    }

    /** Adds a ladder dash, counted from the middle, negative above it. */
    private void addDash(float centerX, float centerY, float reference, int dash) {
        float half = mLadderDashes[Math.abs(dash) - 1] / 2;
        addLine(centerX, centerY, reference, -half, half, dash * mLadderStep);
    }

    /** The target in the middle and the dot, which drops into it as the phone lies flat. */
    private void drawTopDown(@NonNull Canvas canvas, float centerX, float centerY, float alpha,
            float lit) {
        int color = mix(mColor, mLevelColor, lit);
        mPath.rewind();
        mPath.addCircle(centerX, centerY, mTarget, Path.Direction.CW);
        draw(canvas, mThinWidth, color, MARK_ALPHA * alpha);

        float across = mOffsetX.getValue() * mOffsetPerDegree;
        float down = mOffsetY.getValue() * mOffsetPerDegree;
        float distance = (float) Math.sqrt(across * across + down * down);
        float farthest = mRing * MAX_OFFSET_RINGS;
        if (distance > farthest) {
            across *= farthest / distance;
            down *= farthest / distance;
        }
        // A disc: a circle half the dot's radius, stroked as wide as that radius.
        mPath.rewind();
        mPath.addCircle(centerX + across, centerY + down, mDot / 2, Path.Direction.CW);
        draw(canvas, mDot, color, alpha);
    }

    /**
     * Adds a segment along a line through a point, turned some degrees clockwise, from one
     * distance along it to another, shifted some distance across it (down, unturned).
     */
    private void addLine(float x, float y, float degrees, float from, float to, float across) {
        double radians = Math.toRadians(degrees);
        float cos = (float) Math.cos(radians);
        float sin = (float) Math.sin(radians);
        float startX = x - across * sin;
        float startY = y + across * cos;
        mPath.moveTo(startX + from * cos, startY + from * sin);
        mPath.lineTo(startX + to * cos, startY + to * sin);
    }

    /** Draws the path over its shadow, so wide, in a colour faded by alpha. */
    private void draw(@NonNull Canvas canvas, float width, @ColorInt int color, float alpha) {
        if (alpha <= 0) {
            return;
        }
        float strength = alpha * Color.alpha(color) / 255f;
        mShadow.draw(canvas, mPath, width, strength);
        mLinePaint.setStrokeWidth(width);
        mLinePaint.setColor((color & 0x00FFFFFF) | (Math.round(255 * strength) << 24));
        canvas.drawPath(mPath, mLinePaint);
    }

    /** A colour part way from one to another, channel by channel, alpha included. */
    @ColorInt
    private static int mix(@ColorInt int from, @ColorInt int to, float fraction) {
        return Color.argb(
                Math.round(Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * fraction),
                Math.round(Color.red(from) + (Color.red(to) - Color.red(from)) * fraction),
                Math.round(Color.green(from) + (Color.green(to) - Color.green(from)) * fraction),
                Math.round(Color.blue(from) + (Color.blue(to) - Color.blue(from)) * fraction));
    }

    private static float clamp(float fraction) {
        return Math.max(0f, Math.min(1f, fraction));
    }

    private float dp(float dp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp,
                getResources().getDisplayMetrics());
    }
}
