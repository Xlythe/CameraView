package com.xlythe.view.camera.gl;

import android.graphics.Bitmap;
import android.graphics.Color;

import androidx.annotation.AnyThread;
import androidx.annotation.FloatRange;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import java.util.Arrays;

/**
 * A finished look for a picture, the way a premium filter is built: a colour grade, then a
 * vignette, then film grain.
 *
 * <p>The grade is a {@link ColorMatrix}, then a {@link ToneCurve}, then a {@link ColorLut}, each
 * optional, and all of it baked into one 3D table of {@value #TABLE_SIZE} samples a side, which
 * is what the preview, the recording and the pictures are all graded with, so a still matches
 * the preview it was taken from. The vignette darkens towards the corners, as a circle in the
 * picture's own proportions. The grain is monochrome, strongest in the mid-tones and absent
 * from pure black and white, as film's is, and sized as a share of the picture so a full-size
 * still and a preview show the same texture.</p>
 *
 * <p>Draw one live with {@link LookFilter}, behind a subject with
 * {@link BackgroundReplacer#setBackgroundLook}, or on a still with
 * {@link com.xlythe.view.camera.edit.PictureEdits.Builder#setLook}.</p>
 */
public final class Look {
    /** Samples along each side of the table a grade is baked into: the size LUT packs ship. */
    static final int TABLE_SIZE = 33;

    /** How far grain at full strength moves a mid-tone, in the 0 to 1 range of a channel. */
    static final float GRAIN_STRENGTH = 0.15f;

    /** The largest grain, as a share of the picture's shorter side. */
    private static final float MAX_GRAIN_SIZE = 0.05f;

    /** The colour matrix, as {@link ColorMatrix} makes one, or null for none. */
    @Nullable private final float[] mColorMatrix;
    /** The tone curves, or null for none. */
    @Nullable private final ToneCurve mToneCurve;
    /** The lookup table, or null for none. */
    @Nullable private final ColorLut mLut;
    /** How much of the look applies, from none at 0 to all of it at 1. */
    private final float mIntensity;
    /** How dark the corners go, from 0 to black at 1, before the intensity. */
    private final float mVignette;
    /** Where the vignette starts, as a share of the way from the centre to a corner. */
    private final float mVignetteStart;
    /** How strong the grain is, from 0 to 1, before the intensity. */
    private final float mGrain;
    /** How large a grain is, as a share of the picture's shorter side. */
    private final float mGrainSize;
    /** The grade baked into a table, made the first time it is asked for; guarded by this. */
    @Nullable private float[] mTable;

    private Look(@NonNull Builder builder) {
        mColorMatrix = builder.mColorMatrix == null ? null : builder.mColorMatrix.clone();
        mToneCurve = builder.mToneCurve;
        mLut = builder.mLut;
        mIntensity = builder.mIntensity;
        mVignette = builder.mVignette;
        mVignetteStart = builder.mVignetteStart;
        mGrain = builder.mGrain;
        mGrainSize = builder.mGrainSize;
    }

    /**
     * Applies the look to a picture in place, as the preview would draw it. The picture must be
     * mutable; its alpha is left as it is.
     *
     * <p>The grain is the same every time for the same picture, but it is not the grain a live
     * preview of it showed, which moves from frame to frame.</p>
     */
    @WorkerThread
    public void apply(@NonNull Bitmap bitmap) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        float[] table = hasGrade() ? table() : null;
        int[] row = new int[width];
        float[] rgb = new float[3];
        for (int y = 0; y < height; y++) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x++) {
                int color = row[x];
                rgb[0] = Color.red(color) / 255f;
                rgb[1] = Color.green(color) / 255f;
                rgb[2] = Color.blue(color) / 255f;
                apply(table, rgb, x + 0.5f, y + 0.5f, width, height, 0f);
                row[x] = Color.argb(Color.alpha(color), Math.round(rgb[0] * 255),
                        Math.round(rgb[1] * 255), Math.round(rgb[2] * 255));
            }
            bitmap.setPixels(row, 0, width, 0, y, width, 1);
        }
    }

    /**
     * One pixel through the look, as the shader in {@link LookShader} draws it.
     *
     * @param table the baked grade, or null for none
     * @param rgb red, green and blue from 0 to 1, replaced by the result
     * @param x the pixel's centre, in pixels from the left
     * @param y the pixel's centre, in pixels from the top
     * @param seed which grain pattern to draw
     */
    @AnyThread
    void apply(@Nullable float[] table, @NonNull float[] rgb, float x, float y, int width,
            int height, float seed) {
        if (table != null) {
            float[] graded = ColorLut.trilinear(table, TABLE_SIZE, rgb[0], rgb[1], rgb[2]);
            System.arraycopy(graded, 0, rgb, 0, 3);
        }
        float vignette = 1 - getVignetteAmount()
                * vignette(x, y, width, height, mVignetteStart);
        float grain = getGrainAmount() == 0 ? 0 : getGrainAmount() * GRAIN_STRENGTH
                * noise(x, y, cellSize(width, height), seed);
        for (int channel = 0; channel < 3; channel++) {
            rgb[channel] *= vignette;
        }
        float luma = luma(rgb);
        float midTone = 2 * luma - 1;
        float weight = 1 - midTone * midTone;
        for (int channel = 0; channel < 3; channel++) {
            rgb[channel] = clamp(rgb[channel] + grain * weight);
        }
    }

    /** Whether the look changes colours at all, so there is a grade to bake. */
    @AnyThread
    boolean hasGrade() {
        return mIntensity > 0 && (mColorMatrix != null || mToneCurve != null || mLut != null);
    }

    /**
     * The grade baked into a table of {@value #TABLE_SIZE} samples a side, red, green and blue
     * for each, red changing fastest, then green: each sample the colour at that point of the
     * lattice graded, and mixed back towards itself by the intensity.
     */
    @AnyThread
    @NonNull
    synchronized float[] table() {
        if (mTable == null) {
            float[] table = new float[TABLE_SIZE * TABLE_SIZE * TABLE_SIZE * 3];
            float step = 1f / (TABLE_SIZE - 1);
            for (int blue = 0; blue < TABLE_SIZE; blue++) {
                for (int green = 0; green < TABLE_SIZE; green++) {
                    for (int red = 0; red < TABLE_SIZE; red++) {
                        float[] in = {red * step, green * step, blue * step};
                        float[] out = grade(in);
                        int at = ColorLut.index(TABLE_SIZE, red, green, blue);
                        for (int channel = 0; channel < 3; channel++) {
                            table[at + channel] = clamp(in[channel]
                                    + (out[channel] - in[channel]) * mIntensity);
                        }
                    }
                }
            }
            mTable = table;
        }
        return mTable;
    }

    /** A colour through the matrix, the curves and the table, without interpolating a bake. */
    @AnyThread
    @NonNull
    float[] grade(@NonNull float[] rgb) {
        float[] out = rgb.clone();
        if (mColorMatrix != null) {
            float[] rgba = ColorMatrix.apply(mColorMatrix, new float[] {out[0], out[1], out[2], 1});
            System.arraycopy(rgba, 0, out, 0, 3);
        }
        if (mToneCurve != null) {
            out[0] = mToneCurve.apply(ToneCurve.RED, out[0]);
            out[1] = mToneCurve.apply(ToneCurve.GREEN, out[1]);
            out[2] = mToneCurve.apply(ToneCurve.BLUE, out[2]);
        }
        if (mLut != null) {
            out = mLut.apply(out);
        }
        for (int channel = 0; channel < 3; channel++) {
            out[channel] = clamp(out[channel]);
        }
        return out;
    }

    /** How dark the vignette makes the corners, with the intensity applied. */
    @AnyThread
    float getVignetteAmount() {
        return mVignette * mIntensity;
    }

    /** Where the vignette starts, as a share of the way from the centre to a corner. */
    @AnyThread
    float getVignetteStart() {
        return mVignetteStart;
    }

    /** How strong the grain is, with the intensity applied. */
    @AnyThread
    float getGrainAmount() {
        return mGrain * mIntensity;
    }

    /** How large a grain is, as a share of the picture's shorter side. */
    @AnyThread
    float getGrainSize() {
        return mGrainSize;
    }

    /**
     * How much of the vignette a point gets: none inside the start, all of it at the corners,
     * smoothly between, measured as a circle in the picture's own proportions.
     */
    @AnyThread
    static float vignette(float x, float y, int width, int height, float start) {
        float dx = x - width / 2f;
        float dy = y - height / 2f;
        float corner = (float) Math.sqrt(width * width + height * height) / 2;
        float distance = (float) Math.sqrt(dx * dx + dy * dy) / corner;
        return smoothstep(start, 1, distance);
    }

    /** The side of one grain in pixels, never less than one. */
    @AnyThread
    float cellSize(int width, int height) {
        return Math.max(1f, mGrainSize * Math.min(width, height));
    }

    /**
     * Smooth noise from -1 to 1, a random value at each corner of a grid of cells eased between,
     * as {@link LookShader}'s grain is.
     */
    @AnyThread
    static float noise(float x, float y, float cellSize, float seed) {
        float cx = x / cellSize;
        float cy = y / cellSize;
        float left = (float) Math.floor(cx);
        float top = (float) Math.floor(cy);
        float fx = cx - left;
        float fy = cy - top;
        float sx = fx * fx * (3 - 2 * fx);
        float sy = fy * fy * (3 - 2 * fy);
        float a = hash(left, top, seed);
        float b = hash(left + 1, top, seed);
        float c = hash(left, top + 1, seed);
        float d = hash(left + 1, top + 1, seed);
        float upper = a + (b - a) * sx;
        float lower = c + (d - c) * sx;
        return upper + (lower - upper) * sy;
    }

    /**
     * A random value from -1 to 1 for a cell, the hash shaders commonly use in place of a noise
     * texture: no state, so every pixel can work its own out.
     */
    @AnyThread
    static float hash(float x, float y, float seed) {
        double value = Math.sin(x * 12.9898 + y * 78.233 + seed) * 43758.5453;
        return (float) (value - Math.floor(value)) * 2 - 1;
    }

    /** Brightness by Rec. 601 weights, as {@link ColorMatrix} measures it. */
    private static float luma(@NonNull float[] rgb) {
        return 0.299f * rgb[0] + 0.587f * rgb[1] + 0.114f * rgb[2];
    }

    private static float smoothstep(float from, float to, float value) {
        float t = clamp((value - from) / (to - from));
        return t * t * (3 - 2 * t);
    }

    private static float clamp(float value) {
        return Math.max(0, Math.min(1, value));
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (!(other instanceof Look)) {
            return false;
        }
        Look look = (Look) other;
        return Arrays.equals(mColorMatrix, look.mColorMatrix)
                && (mToneCurve == null ? look.mToneCurve == null
                        : mToneCurve.equals(look.mToneCurve))
                && (mLut == null ? look.mLut == null : mLut.equals(look.mLut))
                && Float.compare(mIntensity, look.mIntensity) == 0
                && Float.compare(mVignette, look.mVignette) == 0
                && Float.compare(mVignetteStart, look.mVignetteStart) == 0
                && Float.compare(mGrain, look.mGrain) == 0
                && Float.compare(mGrainSize, look.mGrainSize) == 0;
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(new Object[] {Arrays.hashCode(mColorMatrix), mToneCurve, mLut,
                mIntensity, mVignette, mVignetteStart, mGrain, mGrainSize});
    }

    @NonNull
    @Override
    public String toString() {
        return "Look{matrix=" + (mColorMatrix != null) + ", curve=" + (mToneCurve != null)
                + ", lut=" + mLut + ", intensity=" + mIntensity + ", vignette=" + mVignette
                + "@" + mVignetteStart + ", grain=" + mGrain + "@" + mGrainSize + "}";
    }

    /** Builds a look. Nothing changes until something is set. */
    public static final class Builder {
        /** The colour matrix, or null. */
        @Nullable private float[] mColorMatrix;
        /** The tone curves, or null. */
        @Nullable private ToneCurve mToneCurve;
        /** The lookup table, or null. */
        @Nullable private ColorLut mLut;
        /** How much of the look applies. */
        private float mIntensity = 1f;
        /** How dark the corners go. */
        private float mVignette;
        /** Where the vignette starts. */
        private float mVignetteStart = 0.5f;
        /** How strong the grain is. */
        private float mGrain;
        /** How large a grain is. */
        private float mGrainSize = 0.002f;

        /** Starts with nothing changed. */
        public Builder() {}

        /** Starts from another look, such as to change how strongly it applies. */
        public Builder(@NonNull Look look) {
            mColorMatrix = look.mColorMatrix == null ? null : look.mColorMatrix.clone();
            mToneCurve = look.mToneCurve;
            mLut = look.mLut;
            mIntensity = look.mIntensity;
            mVignette = look.mVignette;
            mVignetteStart = look.mVignetteStart;
            mGrain = look.mGrain;
            mGrainSize = look.mGrainSize;
        }

        /**
         * The first step of the grade, as {@link ColorMatrix} makes one, or none for null.
         *
         * @throws IllegalArgumentException if the matrix is not one {@link ColorMatrix} makes
         */
        @NonNull
        public Builder setColorMatrix(@Nullable float[] matrix) {
            if (matrix != null && matrix.length != ColorMatrix.SIZE) {
                throw new IllegalArgumentException("A colour matrix is " + ColorMatrix.SIZE
                        + " floats, not " + matrix.length);
            }
            mColorMatrix = matrix == null ? null : matrix.clone();
            return this;
        }

        /** The second step of the grade, after the colour matrix, or none for null. */
        @NonNull
        public Builder setToneCurve(@Nullable ToneCurve curve) {
            mToneCurve = curve;
            return this;
        }

        /** The last step of the grade, after the curves, or none for null. */
        @NonNull
        public Builder setLut(@Nullable ColorLut lut) {
            mLut = lut;
            return this;
        }

        /**
         * How much of the whole look applies: the grade mixed with the original colours, and
         * the vignette and grain scaled, so a slider can take a look from none to full.
         */
        @NonNull
        public Builder setIntensity(@FloatRange(from = 0, to = 1) float intensity) {
            mIntensity = checked(intensity, 0, 1, "Intensity");
            return this;
        }

        /**
         * Darkens towards the corners.
         *
         * @param amount how dark the corners go, from none at 0 to black at 1
         * @param start where the darkening starts, as a share of the way from the centre to a
         *     corner, from 0 to just short of 1
         */
        @NonNull
        public Builder setVignette(@FloatRange(from = 0, to = 1) float amount,
                @FloatRange(from = 0, to = 0.99) float start) {
            mVignette = checked(amount, 0, 1, "Vignette");
            mVignetteStart = checked(start, 0, 0.99f, "Vignette start");
            return this;
        }

        /**
         * Adds film grain.
         *
         * @param amount how strong it is, from none at 0 to 1, which moves a mid-tone by about a
         *     seventh of its range
         * @param size how large a grain is, as a share of the picture's shorter side, from 0
         *     for a single pixel to 0.05; 0.002 is fine 35mm grain on a phone screen
         */
        @NonNull
        public Builder setGrain(@FloatRange(from = 0, to = 1) float amount,
                @FloatRange(from = 0, to = MAX_GRAIN_SIZE) float size) {
            mGrain = checked(amount, 0, 1, "Grain");
            mGrainSize = checked(size, 0, MAX_GRAIN_SIZE, "Grain size");
            return this;
        }

        @NonNull
        public Look build() {
            return new Look(this);
        }

        private static float checked(float value, float min, float max, @NonNull String name) {
            if (!(value >= min && value <= max)) {
                throw new IllegalArgumentException(
                        name + " is from " + min + " to " + max + ": " + value);
            }
            return value;
        }
    }
}
