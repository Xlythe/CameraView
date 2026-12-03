package com.xlythe.view.camera.edit;

import android.os.Parcel;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.IntRange;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.ui.Motion;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.Arrays;
import java.util.List;

/**
 * Where an {@link Overlay} item stands at a moment of a video: any of its middle, scale, turn and
 * opacity, and how it gets there from the keyframe before. A value a keyframe leaves unset is
 * NaN, and the item's other keyframes, or the item itself, decide it; see
 * {@link Overlay#at(long)}. Keyframes are immutable.
 */
public final class Keyframe {
    /** How an item moves from the keyframe before to this one. */
    @IntDef({EASING_LINEAR, EASING_IN, EASING_OUT, EASING_IN_OUT, EASING_SPRING})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Easing {}

    /** At an even pace. The default. */
    public static final int EASING_LINEAR = 0;
    /** Starting slowly and speeding up, on a cubic curve. */
    public static final int EASING_IN = 1;
    /** Starting quickly and slowing down to arrive, on a cubic curve. */
    public static final int EASING_OUT = 2;
    /** Slowly at both ends and quickest halfway, on a cubic curve. */
    public static final int EASING_IN_OUT = 3;
    /**
     * On a spring: quickly at first, a little past the keyframe and back, and at rest by its
     * time. A scale or opacity carried past its range stops at its end.
     */
    public static final int EASING_SPRING = 4;

    /** Which value of a keyframe {@link #valueAt} reads. */
    @IntDef({CENTER_X, CENTER_Y, SCALE, ROTATION, OPACITY})
    @Retention(RetentionPolicy.SOURCE)
    @interface Property {}

    static final int CENTER_X = 0;
    static final int CENTER_Y = 1;
    static final int SCALE = 2;
    static final int ROTATION = 3;
    static final int OPACITY = 4;

    /** When, in milliseconds from when the item starts showing. */
    private final long mTimeMillis;
    /** The item's middle, scale, turn and opacity, by {@link Property}, each NaN where unset. */
    @NonNull private final float[] mValues;
    /** How the item moves from the keyframe before to this one. */
    @Easing private final int mEasing;

    private Keyframe(long timeMillis, @NonNull float[] values, @Easing int easing) {
        mTimeMillis = timeMillis;
        mValues = values;
        mEasing = easing;
    }

    /** When the item stands here, in milliseconds from when it starts showing. */
    @AnyThread
    public long getTimeMillis() {
        return mTimeMillis;
    }

    /** Where the item's middle is across, in the picture's units, or NaN if this leaves it. */
    @AnyThread
    public float getCenterX() {
        return mValues[CENTER_X];
    }

    /** Where the item's middle is down, in the picture's units, or NaN if this leaves it. */
    @AnyThread
    public float getCenterY() {
        return mValues[CENTER_Y];
    }

    /** The item's scale, or NaN if this leaves it. */
    @AnyThread
    public float getScale() {
        return mValues[SCALE];
    }

    /**
     * How far the item is turned clockwise, in degrees, or NaN if this leaves it. It is not
     * wrapped, so a keyframe at 360 after one at 0 turns the item a full circle.
     */
    @AnyThread
    public float getRotationDegrees() {
        return mValues[ROTATION];
    }

    /** How opaque the item is, from 0 to 1, or NaN if this leaves it. */
    @AnyThread
    public float getOpacity() {
        return mValues[OPACITY];
    }

    /** How the item moves from the keyframe before to this one. */
    @AnyThread
    @Easing
    public int getEasing() {
        return mEasing;
    }

    /**
     * A value of an item at a moment, from the keyframes, in time order, that set it: held
     * before the first and after the last, and eased between two.
     *
     * <p>The moment is in microseconds, the unit of a video frame's presentation time, so a frame
     * between two milliseconds gets the value at its own time rather than at a rounded one.</p>
     *
     * @param timeUs the moment, in microseconds from when the item starts showing
     * @param otherwise the value if no keyframe sets it
     */
    @AnyThread
    static float valueAt(@NonNull List<Keyframe> keyframes, @Property int property,
            long timeUs, float otherwise) {
        Keyframe before = null;
        for (Keyframe keyframe : keyframes) {
            float value = keyframe.mValues[property];
            if (Float.isNaN(value)) {
                continue;
            }
            long keyframeUs = keyframe.mTimeMillis * 1000;
            if (keyframeUs >= timeUs) {
                if (before == null || keyframeUs == timeUs) {
                    return value;
                }
                float from = before.mValues[property];
                long beforeUs = before.mTimeMillis * 1000;
                float progress = (float) ((timeUs - beforeUs) / (double) (keyframeUs - beforeUs));
                return from + (value - from) * ease(keyframe.mEasing, progress);
            }
            before = keyframe;
        }
        return before == null ? otherwise : before.mValues[property];
    }

    /**
     * How far along an easing is at a share of its time from 0 to 1: from 0 to 1, except that a
     * spring goes a little past 1 before it settles there.
     */
    @AnyThread
    static float ease(@Easing int easing, float progress) {
        switch (easing) {
            case EASING_SPRING:
                // The library's one spring, so an item settles as everything else it draws does.
                return Motion.spring(progress);
            case EASING_IN:
                return progress * progress * progress;
            case EASING_OUT: {
                float left = 1f - progress;
                return 1f - left * left * left;
            }
            case EASING_IN_OUT: {
                if (progress < 0.5f) {
                    return 4f * progress * progress * progress;
                }
                float left = 2f - 2f * progress;
                return 1f - left * left * left / 2f;
            }
            case EASING_LINEAR:
            default:
                return progress;
        }
    }

    void writeToParcel(@NonNull Parcel out) {
        out.writeLong(mTimeMillis);
        out.writeFloatArray(mValues);
        out.writeInt(mEasing);
    }

    @NonNull
    static Keyframe readFromParcel(@NonNull Parcel in) {
        long time = in.readLong();
        float[] values = in.createFloatArray();
        int easing = in.readInt();
        float[] kept = unset();
        if (values != null) {
            System.arraycopy(values, 0, kept, 0, Math.min(values.length, kept.length));
        }
        return new Keyframe(time, kept, easing);
    }

    private static float[] unset() {
        float[] values = new float[OPACITY + 1];
        Arrays.fill(values, Float.NaN);
        return values;
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (!(other instanceof Keyframe)) {
            return false;
        }
        Keyframe that = (Keyframe) other;
        // Arrays.equals compares floats by their bits, so two unset values, both NaN, match.
        return mTimeMillis == that.mTimeMillis && mEasing == that.mEasing
                && Arrays.equals(mValues, that.mValues);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * (int) (mTimeMillis ^ (mTimeMillis >>> 32)) + mEasing)
                + Arrays.hashCode(mValues);
    }

    @NonNull
    @Override
    public String toString() {
        return "Keyframe{at=" + mTimeMillis + "ms, values=" + Arrays.toString(mValues)
                + ", easing=" + mEasing + "}";
    }

    /** Builds a keyframe. */
    public static final class Builder {
        /** When, in milliseconds from when the item starts showing. */
        private final long mTimeMillis;
        /** The values set so far, by {@link Property}, each NaN where unset. */
        @NonNull private final float[] mValues;
        /** How the item moves from the keyframe before to this one. */
        @Easing private int mEasing = EASING_LINEAR;

        /** A keyframe at a moment, in milliseconds from when the item starts showing. */
        public Builder(@IntRange(from = 0) long timeMillis) {
            if (timeMillis < 0) {
                throw new IllegalArgumentException("A keyframe is at 0 or later: " + timeMillis);
            }
            mTimeMillis = timeMillis;
            mValues = unset();
        }

        /**
         * Starts from another keyframe: its moment, the values it sets and leaves, and its
         * easing, such as to change only how an item arrives there.
         */
        public Builder(@NonNull Keyframe keyframe) {
            mTimeMillis = keyframe.mTimeMillis;
            mValues = keyframe.mValues.clone();
            mEasing = keyframe.mEasing;
        }

        /** Where the item's middle is, in the picture's units. */
        @NonNull
        public Builder setCenter(float x, float y) {
            if (Float.isNaN(x) || Float.isNaN(y) || Float.isInfinite(x) || Float.isInfinite(y)) {
                throw new IllegalArgumentException("A middle is a point: " + x + ", " + y);
            }
            mValues[CENTER_X] = x;
            mValues[CENTER_Y] = y;
            return this;
        }

        /** The item's scale, which is positive. */
        @NonNull
        public Builder setScale(float scale) {
            if (!(scale > 0) || Float.isInfinite(scale)) {
                throw new IllegalArgumentException("A scale is positive: " + scale);
            }
            mValues[SCALE] = scale;
            return this;
        }

        /** How far the item is turned clockwise, in degrees, unwrapped. */
        @NonNull
        public Builder setRotationDegrees(float degrees) {
            if (Float.isNaN(degrees) || Float.isInfinite(degrees)) {
                throw new IllegalArgumentException("A turn is a number: " + degrees);
            }
            mValues[ROTATION] = degrees;
            return this;
        }

        /** How opaque the item is, from 0 for invisible to 1. */
        @NonNull
        public Builder setOpacity(float opacity) {
            if (!(opacity >= 0f && opacity <= 1f)) {
                throw new IllegalArgumentException("An opacity is 0 to 1: " + opacity);
            }
            mValues[OPACITY] = opacity;
            return this;
        }

        /** How the item moves from the keyframe before to this one: linear by default. */
        @NonNull
        public Builder setEasing(@Easing int easing) {
            mEasing = easing;
            return this;
        }

        @NonNull
        public Keyframe build() {
            return new Keyframe(mTimeMillis, mValues.clone(), mEasing);
        }
    }
}
