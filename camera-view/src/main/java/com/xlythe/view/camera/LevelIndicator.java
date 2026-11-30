package com.xlythe.view.camera;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.util.TypedValue;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;

/**
 * The level {@link CameraView} draws over its preview while the phone is held nearly upright, in
 * portrait or landscape: a short line along the real horizon, which turns as the phone rolls,
 * between two fixed marks along the screen's own horizontal. Within a degree of level the line
 * snaps onto the marks and the three turn the theme's {@code colorControlActivated}; otherwise
 * they are its {@code colorControlNormal}.
 *
 * <p>It fades in once the phone is within {@value #UPRIGHT_DEGREES} degrees of upright and rolled
 * no more than {@value #ROLL_DEGREES} degrees from portrait or landscape, and fades out beyond,
 * which includes the phone pointing down at a table. It reads the rotation vector, or gravity
 * where there is none, or the accelerometer, and only while it is attached, shown and its window
 * is visible.</p>
 */
final class LevelIndicator extends View implements SensorEventListener {
    /** How far from upright the screen may lean, towards or away, while the level shows. */
    static final float UPRIGHT_DEGREES = 10f;

    /** How far from portrait or landscape the phone may roll while the level shows. */
    static final float ROLL_DEGREES = 20f;

    /** How much further either limit must be crossed to hide a level that shows. */
    static final float HYSTERESIS_DEGREES = 2f;

    /** Within this many degrees of level, the line snaps level and lights up. */
    static final float LEVEL_DEGREES = 1f;

    /** How long the level takes to fade in or out. */
    private static final long FADE_MILLIS = 180;

    /**
     * How much of each new reading is taken, so the line glides rather than trembles. The rest is
     * the readings before.
     */
    static final float SMOOTHING = 0.25f;

    /** The turning line's length, as a fraction of the preview's shorter side. */
    private static final float LINE_FRACTION = 0.22f;

    /** The gap between the turning line's ends and the fixed marks, in dp. */
    private static final float GAP_DP = 6f;

    /** Each fixed mark's length, in dp. */
    private static final float MARK_DP = 24f;

    /** How wide the lines are, in dp. */
    private static final float LINE_DP = 1.5f;

    /** How much wider than a line its shadow is, each side, in dp. */
    private static final float SHADOW_SPREAD_DP = 0.75f;

    /** Under each line, so it shows against a bright scene. */
    @ColorInt
    private static final int SHADOW_COLOR = 0x40000000;

    /** The level's colour while level when the theme has no colorControlActivated. */
    @ColorInt
    static final int FALLBACK_LEVEL_COLOR = 0xFFFFD54F;

    /** Draws the lines. */
    private final Paint mLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Draws the shadow under each line. */
    private final Paint mShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** The shadow, then the lines over it: the order everything is drawn in. */
    private final Paint[] mPaints = {mShadowPaint, mLinePaint};

    /** The part of the view the preview shows in, whose middle the level sits in. */
    private final RectF mArea = new RectF();

    /** Turns a rotation vector into a matrix. Reused for every reading. */
    private final float[] mRotation = new float[9];

    /** The first four values of a rotation vector, which every release takes. */
    private final float[] mQuaternion = new float[4];

    /** Up, in the device's own axes, smoothed; all zero before the first reading. */
    private final float[] mUp = new float[3];

    /** Reads the sensors; null where there is no sensor service. */
    @Nullable
    private final SensorManager mSensorManager;

    /** The sensor read, or null on a device with none that says where up is. */
    @Nullable
    private final Sensor mSensor;

    /** The colour of the lines while not level. */
    @ColorInt
    private int mColor;

    /** The colour of the lines while level. */
    @ColorInt
    private int mLevelColor;

    /** Whether the sensor is being read. */
    private boolean mListening;

    /** Whether the window the level is in is visible, as it last said. */
    private boolean mWindowVisible;

    /** Whether the phone is held upright enough, and in portrait or landscape, to show it. */
    private boolean mShown;

    /** Where the horizon runs across the view, in degrees clockwise from the view's horizontal. */
    private float mHorizonDegrees;

    /** The quarter turn of the view's horizontal the horizon is nearest, in degrees. */
    private float mReferenceDegrees;

    LevelIndicator(@NonNull Context context) {
        super(context);
        mLinePaint.setStyle(Paint.Style.STROKE);
        mLinePaint.setStrokeCap(Paint.Cap.ROUND);
        mLinePaint.setStrokeWidth(dp(LINE_DP));
        mShadowPaint.setStyle(Paint.Style.STROKE);
        mShadowPaint.setStrokeCap(Paint.Cap.ROUND);
        mShadowPaint.setColor(SHADOW_COLOR);
        mShadowPaint.setStrokeWidth(dp(LINE_DP + 2 * SHADOW_SPREAD_DP));
        mColor = PreviewGrid.themeColor(context, android.R.attr.colorControlNormal,
                PreviewGrid.FALLBACK_COLOR);
        mLevelColor = PreviewGrid.themeColor(context, android.R.attr.colorControlActivated,
                PreviewGrid.themeColor(context, android.R.attr.colorAccent,
                        FALLBACK_LEVEL_COLOR));
        mSensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        mSensor = chooseSensor(mSensorManager);
        // Hidden until a reading says the phone is upright.
        setAlpha(0f);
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
            mSensorManager.registerListener(this, mSensor, SensorManager.SENSOR_DELAY_GAME);
        } else {
            mSensorManager.unregisterListener(this);
            // A reading from before is stale by the time it is shown again.
            mUp[0] = mUp[1] = mUp[2] = 0;
            mShown = false;
            animate().cancel();
            setAlpha(0f);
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
     * orientation, y to its top and z out of the screen - and works out whether to show the level
     * and where the horizon runs.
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
        if (mUp[0] == 0 && mUp[1] == 0 && mUp[2] == 0) {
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
     * Works out from up where the horizon runs across a view turned a number of degrees from the
     * device's natural orientation, and whether the level shows.
     */
    @VisibleForTesting
    @UiThread
    void update(float x, float y, float z, int displayDegrees) {
        float inPlane = (float) Math.sqrt(x * x + y * y);
        // How far the screen leans from upright: none when up lies in the screen's plane.
        float lean = (float) Math.toDegrees(Math.atan2(Math.abs(z), inPlane));
        // The horizon runs at right angles to up. In the screen's coordinates, which run down
        // rather than up, that is this many degrees clockwise from across, in the natural
        // orientation; the view is turned on from there by the display's rotation.
        float horizon = (float) Math.toDegrees(Math.atan2(x, y)) - displayDegrees;
        horizon = within180(horizon);
        float reference = Math.round(horizon / 90f) * 90f;
        float roll = horizon - reference;

        float leanLimit = UPRIGHT_DEGREES + (mShown ? HYSTERESIS_DEGREES : 0);
        float rollLimit = ROLL_DEGREES + (mShown ? HYSTERESIS_DEGREES : 0);
        boolean shown = inPlane > 0 && lean <= leanLimit && Math.abs(roll) <= rollLimit;
        mHorizonDegrees = horizon;
        mReferenceDegrees = reference;
        if (shown != mShown) {
            mShown = shown;
            animate().cancel();
            animate().alpha(shown ? 1f : 0f).setDuration(FADE_MILLIS);
        }
        invalidate();
    }

    /** Whether the phone is held so the level shows, for tests. */
    @VisibleForTesting
    boolean isLevelShown() {
        return mShown;
    }

    /** Whether the phone is within a degree of level, so the line snaps and lights up. */
    @VisibleForTesting
    boolean isLevel() {
        return Math.abs(mHorizonDegrees - mReferenceDegrees) < LEVEL_DEGREES;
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

    // ---------- Drawing ----------

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        if (!mShown && getAlpha() == 0f) {
            return;
        }
        float left = mArea.isEmpty() ? 0 : mArea.left;
        float top = mArea.isEmpty() ? 0 : mArea.top;
        float width = mArea.isEmpty() ? getWidth() : mArea.width();
        float height = mArea.isEmpty() ? getHeight() : mArea.height();
        float centerX = left + width / 2f;
        float centerY = top + height / 2f;
        float half = Math.min(width, height) * LINE_FRACTION / 2f;
        float gap = dp(GAP_DP);
        float mark = dp(MARK_DP);
        boolean level = isLevel();
        mLinePaint.setColor(level ? mLevelColor : mColor);
        float horizon = level ? mReferenceDegrees : mHorizonDegrees;

        for (Paint paint : mPaints) {
            int saved = canvas.save();
            canvas.rotate(mReferenceDegrees, centerX, centerY);
            canvas.drawLine(centerX - half - gap - mark, centerY, centerX - half - gap, centerY,
                    paint);
            canvas.drawLine(centerX + half + gap, centerY, centerX + half + gap + mark, centerY,
                    paint);
            canvas.restoreToCount(saved);
            saved = canvas.save();
            canvas.rotate(horizon, centerX, centerY);
            canvas.drawLine(centerX - half, centerY, centerX + half, centerY, paint);
            canvas.restoreToCount(saved);
        }
    }

    private float dp(float dp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp,
                getResources().getDisplayMetrics());
    }
}
