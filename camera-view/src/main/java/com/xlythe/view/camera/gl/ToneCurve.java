package com.xlythe.view.camera.gl;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;

/**
 * Tone curves, as a photo editor's Curves panel draws them: one for brightness, applied to every
 * channel, then one each for red, green and blue. Each passes through the points it is given,
 * from the darkest input at 0 to the brightest at 1, and is flat beyond its first and last.
 *
 * <p>Between points the curve is a monotone cubic (Fritsch and Carlson, 1980): smooth, and never
 * above or below the points either side of it, so a curve that rises between two points rises
 * all the way and a curve that does not cross itself never inverts a tone.</p>
 *
 * <p>Use one in a {@link Look}, in the preview, the recording and the pictures alike.</p>
 */
public final class ToneCurve {
    /** The red channel, for {@link #apply(int, float)}. */
    public static final int RED = 0;
    /** The green channel. */
    public static final int GREEN = 1;
    /** The blue channel. */
    public static final int BLUE = 2;

    /** The points of a curve that changes nothing: black stays black and white stays white. */
    private static final float[] STRAIGHT = {0, 0, 1, 1};

    /** The brightness curve, as x then y for each point, x rising. */
    private final float[] mMaster;
    /** Red's curve, applied after the brightness curve. */
    private final float[] mRed;
    /** Green's curve, applied after the brightness curve. */
    private final float[] mGreen;
    /** Blue's curve, applied after the brightness curve. */
    private final float[] mBlue;
    /** The slope at each of the brightness curve's points. */
    private final float[] mMasterSlopes;
    /** The slope at each of red's points. */
    private final float[] mRedSlopes;
    /** The slope at each of green's points. */
    private final float[] mGreenSlopes;
    /** The slope at each of blue's points. */
    private final float[] mBlueSlopes;

    private ToneCurve(@NonNull Builder builder) {
        mMaster = builder.mMaster.clone();
        mRed = builder.mRed.clone();
        mGreen = builder.mGreen.clone();
        mBlue = builder.mBlue.clone();
        mMasterSlopes = slopes(mMaster);
        mRedSlopes = slopes(mRed);
        mGreenSlopes = slopes(mGreen);
        mBlueSlopes = slopes(mBlue);
    }

    /**
     * An S-shaped brightness curve: shadows darker and highlights brighter, with mid-grey left
     * where it is.
     *
     * @param amount 0 changes nothing, 1 is strong
     */
    @AnyThread
    @NonNull
    public static ToneCurve contrast(float amount) {
        float shift = 0.08f * clamp(amount);
        return new Builder().setMaster(0, 0, 0.25f, 0.25f - shift, 0.5f, 0.5f,
                0.75f, 0.75f + shift, 1, 1).build();
    }

    /**
     * Lifts black towards grey and lowers white a little, the washed-out finish of a faded
     * print.
     *
     * @param amount 0 changes nothing, 1 lifts black to a quarter of the way to white
     */
    @AnyThread
    @NonNull
    public static ToneCurve fade(float amount) {
        float lift = 0.25f * clamp(amount);
        return new Builder().setMaster(0, lift, 0.5f, 0.5f + lift / 4, 1, 1 - lift / 5).build();
    }

    /**
     * Runs one channel of a colour through its curves: the brightness curve, then the channel's
     * own.
     *
     * @param channel {@link #RED}, {@link #GREEN} or {@link #BLUE}
     * @param value the channel, from 0 to 1
     * @return the channel after the curves, from 0 to 1
     */
    @AnyThread
    public float apply(int channel, float value) {
        float master = evaluate(mMaster, mMasterSlopes, value);
        switch (channel) {
            case RED:
                return evaluate(mRed, mRedSlopes, master);
            case GREEN:
                return evaluate(mGreen, mGreenSlopes, master);
            case BLUE:
                return evaluate(mBlue, mBlueSlopes, master);
            default:
                throw new IllegalArgumentException("Not a channel: " + channel);
        }
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (!(other instanceof ToneCurve)) {
            return false;
        }
        ToneCurve curve = (ToneCurve) other;
        return Arrays.equals(mMaster, curve.mMaster) && Arrays.equals(mRed, curve.mRed)
                && Arrays.equals(mGreen, curve.mGreen) && Arrays.equals(mBlue, curve.mBlue);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(new int[] {Arrays.hashCode(mMaster), Arrays.hashCode(mRed),
                Arrays.hashCode(mGreen), Arrays.hashCode(mBlue)});
    }

    @NonNull
    @Override
    public String toString() {
        return "ToneCurve{master=" + Arrays.toString(mMaster) + ", red=" + Arrays.toString(mRed)
                + ", green=" + Arrays.toString(mGreen) + ", blue=" + Arrays.toString(mBlue) + "}";
    }

    /** Where a curve is at x, between its points by the cubic, flat beyond the first and last. */
    private static float evaluate(@NonNull float[] points, @NonNull float[] slopes, float x) {
        int count = points.length / 2;
        if (x <= points[0]) {
            return clamp(points[1]);
        }
        if (x >= points[(count - 1) * 2]) {
            return clamp(points[(count - 1) * 2 + 1]);
        }
        int segment = 0;
        while (segment < count - 2 && x > points[(segment + 1) * 2]) {
            segment++;
        }
        float x0 = points[segment * 2];
        float y0 = points[segment * 2 + 1];
        float x1 = points[segment * 2 + 2];
        float y1 = points[segment * 2 + 3];
        float width = x1 - x0;
        float t = (x - x0) / width;
        float t2 = t * t;
        float t3 = t2 * t;
        // The cubic Hermite basis, with each end's slope scaled to the segment's width.
        float y = (2 * t3 - 3 * t2 + 1) * y0
                + (t3 - 2 * t2 + t) * width * slopes[segment]
                + (-2 * t3 + 3 * t2) * y1
                + (t3 - t2) * width * slopes[segment + 1];
        return clamp(y);
    }

    /**
     * The slope at each point that keeps the curve monotone between points (Fritsch-Carlson):
     * the mean of the slopes either side, zero at a peak or a plateau, and limited where a large
     * step beside a small one would overshoot.
     */
    @NonNull
    private static float[] slopes(@NonNull float[] points) {
        int count = points.length / 2;
        float[] secants = new float[count - 1];
        for (int i = 0; i < count - 1; i++) {
            secants[i] = (points[i * 2 + 3] - points[i * 2 + 1])
                    / (points[i * 2 + 2] - points[i * 2]);
        }
        float[] slopes = new float[count];
        slopes[0] = secants[0];
        slopes[count - 1] = secants[count - 2];
        for (int i = 1; i < count - 1; i++) {
            slopes[i] = secants[i - 1] * secants[i] <= 0 ? 0 : (secants[i - 1] + secants[i]) / 2;
        }
        for (int i = 0; i < count - 1; i++) {
            if (secants[i] == 0) {
                slopes[i] = 0;
                slopes[i + 1] = 0;
                continue;
            }
            float alpha = slopes[i] / secants[i];
            float beta = slopes[i + 1] / secants[i];
            float length = alpha * alpha + beta * beta;
            if (length > 9) {
                float tau = 3 / (float) Math.sqrt(length);
                slopes[i] = tau * alpha * secants[i];
                slopes[i + 1] = tau * beta * secants[i];
            }
        }
        return slopes;
    }

    private static float clamp(float value) {
        return Math.max(0, Math.min(1, value));
    }

    /** Builds curves. Each starts straight, changing nothing. */
    public static final class Builder {
        /** The brightness curve's points. */
        private float[] mMaster = STRAIGHT;
        /** Red's points. */
        private float[] mRed = STRAIGHT;
        /** Green's points. */
        private float[] mGreen = STRAIGHT;
        /** Blue's points. */
        private float[] mBlue = STRAIGHT;

        /** Starts with every curve straight. */
        public Builder() {}

        /**
         * The brightness curve, applied to every channel before its own curve.
         *
         * @param points x then y for each point, from 0 to 1, x rising; at least two points
         * @throws IllegalArgumentException if the points are fewer than two, out of range, or
         *     not in rising x
         */
        @NonNull
        public Builder setMaster(@NonNull float... points) {
            mMaster = checked(points);
            return this;
        }

        /** Red's curve, as {@link #setMaster} takes one. */
        @NonNull
        public Builder setRed(@NonNull float... points) {
            mRed = checked(points);
            return this;
        }

        /** Green's curve, as {@link #setMaster} takes one. */
        @NonNull
        public Builder setGreen(@NonNull float... points) {
            mGreen = checked(points);
            return this;
        }

        /** Blue's curve, as {@link #setMaster} takes one. */
        @NonNull
        public Builder setBlue(@NonNull float... points) {
            mBlue = checked(points);
            return this;
        }

        @NonNull
        public ToneCurve build() {
            return new ToneCurve(this);
        }

        @NonNull
        private static float[] checked(@NonNull float[] points) {
            if (points.length < 4 || points.length % 2 != 0) {
                throw new IllegalArgumentException(
                        "A curve is at least two points, x then y: " + Arrays.toString(points));
            }
            for (int i = 0; i < points.length; i++) {
                if (!(points[i] >= 0 && points[i] <= 1)) {
                    throw new IllegalArgumentException(
                            "Curve points are from 0 to 1: " + Arrays.toString(points));
                }
                if (i % 2 == 0 && i > 0 && !(points[i] > points[i - 2])) {
                    throw new IllegalArgumentException(
                            "A curve's points rise in x: " + Arrays.toString(points));
                }
            }
            return points.clone();
        }
    }
}
