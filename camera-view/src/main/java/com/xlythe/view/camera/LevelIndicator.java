package com.xlythe.view.camera;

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
import android.view.HapticFeedbackConstants;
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

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * The level {@link CameraView} draws over its preview. It has two modes, and fades between them.
 *
 * <p><b>Upright,</b> in portrait or landscape: a line along the real horizon, which turns as the
 * phone rolls, between two fixed marks along the screen's own horizontal. Within a degree of
 * level the line straightens and grows to meet the marks, so the three join into one line; it
 * eases into the theme's {@code colorControlActivated} and the phone ticks once. Leaving level
 * undoes it all.</p>
 *
 * <p><b>Top-down,</b> pointing at the floor or the ceiling: a fixed crosshair with an open centre
 * and a small moving one, which marks where straight down (or up) is. Within a degree of flat the
 * moving one slots into the hole and the two join into one cross, lit, with the same tick.</p>
 *
 * <p>Everything eases towards the sensor with critically damped springs, stepped on every frame,
 * and jumps straight to where it is heading when the system turns animation off. It reads the
 * rotation vector, or gravity where there is none, or the accelerometer, and only while it is
 * attached, shown and its window is visible.</p>
 */
final class LevelIndicator extends View implements SensorEventListener {
    /** How far from upright the screen may lean, towards or away, while the upright level shows. */
    static final float UPRIGHT_DEGREES = 10f;

    /** How far from portrait or landscape the phone may roll while the upright level shows. */
    static final float ROLL_DEGREES = 20f;

    /**
     * How far from flat the phone may tilt, facing the floor or the ceiling, while the top-down
     * level shows.
     */
    static final float FLAT_DEGREES = 20f;

    /** How much further any of those limits must be crossed to leave a mode that shows. */
    static final float HYSTERESIS_DEGREES = 2f;

    /** Within this many degrees of level, or of flat, the level joins up and lights. */
    static final float LEVEL_DEGREES = 1f;

    /**
     * How much further than {@link #LEVEL_DEGREES} the phone must go to come apart again, so the
     * level never flickers, or ticks twice, at the threshold.
     */
    static final float LEVEL_HYSTERESIS_DEGREES = 0.5f;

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

    /** How fast the level joins up and lights, and comes apart, likewise; a little brisker. */
    static final float JOIN_RATE = 26f;

    /** The step for the first frame of a run, when there is no frame before to measure from. */
    private static final float FIRST_FRAME_SECONDS = 1 / 60f;

    /** The longest step one frame takes, so a stalled frame eases rather than jumps. */
    private static final float MAX_FRAME_SECONDS = 0.05f;

    /** How often frames are stepped where there is no Choreographer, in milliseconds. */
    private static final long FALLBACK_FRAME_MILLIS = 16;

    /** Below this, a mode has faded out, and comes back where the phone is rather than easing. */
    private static final float FADED = 0.02f;

    /** The turning line's length, as a fraction of the preview's shorter side. */
    static final float LINE_FRACTION = 0.30f;

    /** The gap between the turning line's ends and the fixed marks while not level, in dp. */
    static final float GAP_DP = 8f;

    /** Each fixed mark's length, in dp. */
    static final float MARK_DP = 32f;

    /** How wide the lines are, in dp. */
    static final float LINE_DP = 2.25f;

    /** Where the fixed crosshair's arms start, from its centre, in dp: the hole left open. */
    static final float CROSS_HOLE_DP = 18f;

    /** Where the fixed crosshair's arms end, from its centre, in dp. */
    static final float CROSS_DP = 40f;

    /** How long the moving crosshair's arms are, from its centre, while not flat, in dp. */
    static final float MOVING_ARM_DP = 12f;

    /** How far the moving crosshair sits from the centre for each degree from flat, in dp. */
    static final float OFFSET_DP_PER_DEGREE = 5f;

    /** The farthest the moving crosshair goes, as a fraction of the preview's shorter side. */
    private static final float MAX_OFFSET_FRACTION = 0.4f;

    /**
     * How far each ring of the halo spreads beyond a line, each side, in dp, outermost first. The
     * rings stack into a soft shadow that reads over a bright sky, without the blur that hardware
     * drawing only does from API 28.
     */
    private static final float[] HALO_SPREAD_DP = {3f, 1.75f, 0.75f};

    /** How strong each ring of the halo is, out of 255, outermost first. */
    private static final int[] HALO_ALPHA = {0x1F, 0x33, 0x4D};

    /** The level's colour while level when the theme has no colorControlActivated. */
    @ColorInt
    static final int FALLBACK_LEVEL_COLOR = 0xFFFFD54F;

    /** Which level shows, if any. */
    @Retention(RetentionPolicy.SOURCE)
    @IntDef({MODE_NONE, MODE_UPRIGHT, MODE_TOP_DOWN})
    @interface Mode {}

    /** Neither: the phone is held at an angle that neither level helps with. */
    static final int MODE_NONE = 0;

    /** The line along the horizon, while the phone is nearly upright. */
    static final int MODE_UPRIGHT = 1;

    /** The crosshairs, while the phone points nearly straight down or up. */
    static final int MODE_TOP_DOWN = 2;

    /** Draws the lines. */
    private final Paint mLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Draws the halo under the lines, one ring at a time. */
    private final Paint mHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /**
     * Every line of one mode, rebuilt each frame. One path, so where lines meet their halos are
     * drawn once rather than darkening the join.
     */
    private final Path mPath = new Path();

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

    /** The drawn roll of the turning line from the fixed marks, in degrees clockwise. */
    private final Spring mRoll = new Spring(FOLLOW_RATE, 0.01f);

    /** How far the upright level has joined up and lit, from 0 to 1. */
    private final Spring mUprightJoin = new Spring(JOIN_RATE, 0.001f);

    /** How much the upright level shows, from 0 to 1. */
    private final Spring mUprightAlpha = new Spring(FOLLOW_RATE, 0.001f);

    /** Where the moving crosshair is drawn across the view, in degrees from flat. */
    private final Spring mOffsetX = new Spring(FOLLOW_RATE, 0.01f);

    /** Where the moving crosshair is drawn down the view, in degrees from flat. */
    private final Spring mOffsetY = new Spring(FOLLOW_RATE, 0.01f);

    /** How far the crosshairs have joined up and lit, from 0 to 1. */
    private final Spring mFlatJoin = new Spring(JOIN_RATE, 0.001f);

    /** How much the top-down level shows, from 0 to 1. */
    private final Spring mTopDownAlpha = new Spring(FOLLOW_RATE, 0.001f);

    /** Every spring, to step them together. */
    private final Spring[] mSprings = {mRoll, mUprightJoin, mUprightAlpha, mOffsetX, mOffsetY,
            mFlatJoin, mTopDownAlpha};

    /** Steps the springs where there is no Choreographer, before API 16. */
    private final Runnable mFallbackFrame =
            () -> onFrame(SystemClock.uptimeMillis() * 1_000_000L);

    /** How wide each ring of the halo is, in pixels, outermost first. */
    private final float[] mHaloWidths = new float[HALO_SPREAD_DP.length];

    /** {@link #GAP_DP} in pixels. */
    private final float mGap;

    /** {@link #MARK_DP} in pixels. */
    private final float mMark;

    /** {@link #CROSS_HOLE_DP} in pixels. */
    private final float mCrossHole;

    /** {@link #CROSS_DP} in pixels. */
    private final float mCross;

    /** {@link #MOVING_ARM_DP} in pixels. */
    private final float mMovingArm;

    /** {@link #OFFSET_DP_PER_DEGREE} in pixels. */
    private final float mOffsetPerDegree;

    /** Steps the springs on each frame from API 16; null until the first frame is asked for. */
    @Nullable
    private FrameTicker mFrameTicker;

    /** The colour of the lines while not level. */
    @ColorInt
    private int mColor;

    /** The colour of the lines while level. */
    @ColorInt
    private int mLevelColor;

    /** The halo under the lines while not level: dark under light lines, light under dark. */
    @ColorInt
    private int mHaloColor;

    /** The halo under the lines while level, likewise. */
    @ColorInt
    private int mLevelHaloColor;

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

    /** Where the horizon runs across the view, in degrees clockwise from the view's horizontal. */
    private float mHorizonDegrees;

    /** The quarter turn of the view's horizontal the horizon is nearest, in degrees. */
    private float mReferenceDegrees;

    /** The quarter turn the fixed marks are drawn along; it holds while the upright level fades. */
    private float mDrawnReferenceDegrees;

    /** Whether a frame is asked for and not yet run. */
    private boolean mFrameScheduled;

    /** When the last frame ran, in nanoseconds, or 0 when the springs are at rest. */
    private long mLastFrameNanos;

    LevelIndicator(@NonNull Context context) {
        super(context);
        float lineWidth = dp(LINE_DP);
        for (int i = 0; i < HALO_SPREAD_DP.length; i++) {
            mHaloWidths[i] = lineWidth + 2 * dp(HALO_SPREAD_DP[i]);
        }
        mGap = dp(GAP_DP);
        mMark = dp(MARK_DP);
        mCrossHole = dp(CROSS_HOLE_DP);
        mCross = dp(CROSS_DP);
        mMovingArm = dp(MOVING_ARM_DP);
        mOffsetPerDegree = dp(OFFSET_DP_PER_DEGREE);
        for (Paint paint : new Paint[] {mLinePaint, mHaloPaint}) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }
        mLinePaint.setStrokeWidth(lineWidth);
        setColors(PreviewGrid.themeColor(context, android.R.attr.colorControlNormal,
                PreviewGrid.FALLBACK_COLOR),
                PreviewGrid.themeColor(context, android.R.attr.colorControlActivated,
                        PreviewGrid.themeColor(context, android.R.attr.colorAccent,
                                FALLBACK_LEVEL_COLOR)));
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

    /** Sets the lines' colour while not level, and while level. */
    @UiThread
    void setColors(@ColorInt int color, @ColorInt int levelColor) {
        mColor = color;
        mLevelColor = levelColor;
        mHaloColor = haloFor(color);
        mLevelHaloColor = haloFor(levelColor);
        invalidate();
    }

    /**
     * A halo that stands a line out from any scene: black under a light line, white under a dark
     * one, as a light theme's colorControlNormal is.
     */
    @ColorInt
    private static int haloFor(@ColorInt int line) {
        float luminance = (0.2126f * Color.red(line) + 0.7152f * Color.green(line)
                + 0.0722f * Color.blue(line)) / 255f;
        return luminance > 0.5f ? Color.BLACK : Color.WHITE;
    }

    @ColorInt
    int getColor() {
        return mColor;
    }

    @ColorInt
    int getLevelColor() {
        return mLevelColor;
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
        // How far the screen leans from upright: none when up lies in the screen's plane, and 90
        // degrees flat on a table. Its complement is how far the phone is from flat.
        float lean = (float) Math.toDegrees(Math.atan2(Math.abs(z), inPlane));
        float tilt = 90f - lean;
        // The horizon runs at right angles to up. In the screen's coordinates, which run down
        // rather than up, that is this many degrees clockwise from across, in the natural
        // orientation; the view is turned on from there by the display's rotation.
        float horizon = within180((float) Math.toDegrees(Math.atan2(x, y)) - displayDegrees);
        float reference = Math.round(horizon / 90f) * 90f;
        float roll = horizon - reference;
        mHorizonDegrees = horizon;
        mReferenceDegrees = reference;

        @Mode int mode = chooseMode(inPlane, lean, roll, tilt);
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
                boolean turned = reference != mDrawnReferenceDegrees;
                mDrawnReferenceDegrees = reference;
                mRoll.setTarget(level ? 0 : roll);
                mUprightJoin.setTarget(level ? 1 : 0);
                if (entering && (turned || mUprightAlpha.getValue() < FADED)) {
                    // Back after fading out, it starts where the phone is, not where it was.
                    mRoll.jumpTo(mRoll.getTarget());
                    mUprightJoin.jumpTo(mUprightJoin.getTarget());
                    mUprightAlpha.jumpTo(0);
                }
                mUprightAlpha.setTarget(1);
                mTopDownAlpha.setTarget(0);
                break;
            case MODE_TOP_DOWN:
                setCrossTarget(x, y, z, inPlane, tilt, displayDegrees, level);
                mFlatJoin.setTarget(level ? 1 : 0);
                if (entering && mTopDownAlpha.getValue() < FADED) {
                    mOffsetX.jumpTo(mOffsetX.getTarget());
                    mOffsetY.jumpTo(mOffsetY.getTarget());
                    mFlatJoin.jumpTo(mFlatJoin.getTarget());
                }
                mTopDownAlpha.setTarget(1);
                mUprightAlpha.setTarget(0);
                break;
            case MODE_NONE:
            default:
                // Each fades out where it was.
                mUprightAlpha.setTarget(0);
                mTopDownAlpha.setTarget(0);
                break;
        }
        animateToTargets();
    }

    /** Which level the phone is held for, holding on to the one showing within the margins. */
    @Mode
    private int chooseMode(float inPlane, float lean, float roll, float tilt) {
        float upright = mMode == MODE_UPRIGHT ? HYSTERESIS_DEGREES : 0;
        if (inPlane > 0 && lean <= UPRIGHT_DEGREES + upright
                && Math.abs(roll) <= ROLL_DEGREES + upright) {
            return MODE_UPRIGHT;
        }
        float flat = mMode == MODE_TOP_DOWN ? HYSTERESIS_DEGREES : 0;
        return tilt <= FLAT_DEGREES + flat ? MODE_TOP_DOWN : MODE_NONE;
    }

    /**
     * Aims the moving crosshair at where straight down is - or straight up, when the phone faces
     * the ceiling - as seen through the back camera, so it moves with the scene as the phone
     * tilts: raise the phone's top and it slides towards the bottom of the screen.
     */
    private void setCrossTarget(float x, float y, float z, float inPlane, float tilt,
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

    /** One light tick, through the view so the user's touch feedback setting decides. */
    private void tick() {
        performHapticFeedback(Build.VERSION.SDK_INT >= 21
                ? HapticFeedbackConstants.CLOCK_TICK : HapticFeedbackConstants.VIRTUAL_KEY);
    }

    /** Whether the upright level shows, for tests. */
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

    /** The drawn roll of the turning line from the marks, in degrees, for tests. */
    @VisibleForTesting
    float getDrawnRollDegrees() {
        return mRoll.getValue();
    }

    /** How far the upright level has joined up and lit, from 0 to 1, for tests. */
    @VisibleForTesting
    float getUprightJoin() {
        return mUprightJoin.getValue();
    }

    /** How far the crosshairs have joined up and lit, from 0 to 1, for tests. */
    @VisibleForTesting
    float getFlatJoin() {
        return mFlatJoin.getValue();
    }

    /** How much the upright level shows, from 0 to 1, for tests. */
    @VisibleForTesting
    float getUprightAlpha() {
        return mUprightAlpha.getValue();
    }

    /** How much the top-down level shows, from 0 to 1, for tests. */
    @VisibleForTesting
    float getTopDownAlpha() {
        return mTopDownAlpha.getValue();
    }

    /** Where the moving crosshair is drawn across the view, in degrees from flat, for tests. */
    @VisibleForTesting
    float getCrossAcrossDegrees() {
        return mOffsetX.getValue();
    }

    /** Where the moving crosshair is drawn down the view, in degrees from flat, for tests. */
    @VisibleForTesting
    float getCrossDownDegrees() {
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
    @VisibleForTesting
    static final class Spring {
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
        float upright = clamp(mUprightAlpha.getValue());
        float topDown = clamp(mTopDownAlpha.getValue());
        if (upright == 0 && topDown == 0) {
            return;
        }
        float left = mArea.isEmpty() ? 0 : mArea.left;
        float top = mArea.isEmpty() ? 0 : mArea.top;
        float width = mArea.isEmpty() ? getWidth() : mArea.width();
        float height = mArea.isEmpty() ? getHeight() : mArea.height();
        float centerX = left + width / 2f;
        float centerY = top + height / 2f;
        float shortSide = Math.min(width, height);
        if (upright > 0) {
            float join = clamp(mUprightJoin.getValue());
            buildUpright(centerX, centerY, shortSide, join);
            drawPath(canvas, upright, join);
        }
        if (topDown > 0) {
            float join = clamp(mFlatJoin.getValue());
            buildTopDown(centerX, centerY, shortSide, join);
            drawPath(canvas, topDown, join);
        }
    }

    /**
     * The turning line between the two fixed marks. Joining, the line straightens (its roll
     * spring heads for 0) and grows by the gap at both ends until it meets the marks.
     */
    private void buildUpright(float centerX, float centerY, float shortSide, float join) {
        float half = shortSide * LINE_FRACTION / 2f;
        float markStart = half + mGap;
        float markEnd = markStart + mMark;
        mPath.rewind();
        addSegment(centerX, centerY, mDrawnReferenceDegrees, -markEnd, -markStart);
        addSegment(centerX, centerY, mDrawnReferenceDegrees, markStart, markEnd);
        float turning = half + mGap * join;
        addSegment(centerX, centerY, mDrawnReferenceDegrees + mRoll.getValue(), -turning,
                turning);
    }

    /**
     * The fixed crosshair, open in the middle, and the moving one. Joining, the moving one's
     * arms grow until they meet the fixed one's, into one cross.
     */
    private void buildTopDown(float centerX, float centerY, float shortSide, float join) {
        mPath.rewind();
        addSegment(centerX, centerY, 0, mCrossHole, mCross);
        addSegment(centerX, centerY, 0, -mCross, -mCrossHole);
        addSegment(centerX, centerY, 90, mCrossHole, mCross);
        addSegment(centerX, centerY, 90, -mCross, -mCrossHole);
        float across = mOffsetX.getValue() * mOffsetPerDegree;
        float down = mOffsetY.getValue() * mOffsetPerDegree;
        float distance = (float) Math.sqrt(across * across + down * down);
        float farthest = shortSide * MAX_OFFSET_FRACTION;
        if (distance > farthest) {
            across *= farthest / distance;
            down *= farthest / distance;
        }
        float arm = mMovingArm + (mCrossHole - mMovingArm) * join;
        addSegment(centerX + across, centerY + down, 0, -arm, arm);
        addSegment(centerX + across, centerY + down, 90, -arm, arm);
    }

    /** Adds a segment along a line through a point, turned some degrees clockwise. */
    private void addSegment(float x, float y, float degrees, float from, float to) {
        double radians = Math.toRadians(degrees);
        float cos = (float) Math.cos(radians);
        float sin = (float) Math.sin(radians);
        mPath.moveTo(x + from * cos, y + from * sin);
        mPath.lineTo(x + to * cos, y + to * sin);
    }

    /** Draws the path over its halo, faded by alpha, and lit as far as it has joined. */
    private void drawPath(@NonNull Canvas canvas, float alpha, float lit) {
        mHaloPaint.setColor(blend(mHaloColor, mLevelHaloColor, lit));
        for (int i = 0; i < mHaloWidths.length; i++) {
            mHaloPaint.setStrokeWidth(mHaloWidths[i]);
            mHaloPaint.setAlpha(Math.round(HALO_ALPHA[i] * alpha));
            canvas.drawPath(mPath, mHaloPaint);
        }
        int color = blend(mColor, mLevelColor, lit);
        mLinePaint.setColor((color & 0x00FFFFFF)
                | (Math.round(Color.alpha(color) * alpha) << 24));
        canvas.drawPath(mPath, mLinePaint);
    }

    /** A colour part way from one to another, channel by channel, alpha included. */
    @ColorInt
    private static int blend(@ColorInt int from, @ColorInt int to, float fraction) {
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
