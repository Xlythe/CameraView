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
 * A finished look for a picture, the way a premium filter is built: halation, then a colour
 * grade, then a vignette, then film grain.
 *
 * <p>Halation is the warm glow film shows around bright lights, where light passes through the
 * emulsion, reflects off the film's base and exposes the red layer again from behind. It's
 * drawn from the picture's highlights, spread in a disc around them and tinted red-orange.</p>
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

    /** The widest halation, as a share of the picture's shorter side. */
    private static final float MAX_HALATION_SIZE = 0.1f;

    /**
     * How many pixels each side of a texel of the highlight map covers. The glow is soft, so
     * it's read from a map this much smaller than the picture, on the GPU and here alike.
     */
    static final int HALATION_SCALE = 8;

    /** How bright a pixel has to be, by its luma from 0 to 1, before it glows. */
    static final float HALATION_THRESHOLD = 0.8f;

    /** The glow's colour: film's red layer, exposed again from behind. */
    static final float[] HALATION_TINT = {1f, 0.36f, 0.12f};

    /** How many points of the highlight map the glow at each pixel reads, in a disc. */
    static final int HALATION_TAPS = 16;

    /** The golden angle, in radians, which spreads the disc's points evenly. */
    private static final double GOLDEN_ANGLE = Math.PI * (3 - Math.sqrt(5));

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
    /** How strong the halation is, from 0 to 1, before the intensity. */
    private final float mHalation;
    /** How far the halation spreads, as a share of the picture's shorter side. */
    private final float mHalationSize;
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
        mHalation = builder.mHalation;
        mHalationSize = builder.mHalationSize;
    }

    /**
     * Applies the look to a picture in place, as the preview would draw it. The picture must be
     * mutable; its alpha is left as it is.
     *
     * <p>The grain is the same every time for the same picture, but it is not the grain a live
     * preview of it showed, which moves from frame to frame. The halation is drawn as the GPU
     * draws it, from the same highlight map and the same disc, to within a level or two.</p>
     */
    @WorkerThread
    public void apply(@NonNull Bitmap bitmap) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        float[] table = hasGrade() ? table() : null;
        Glow glow = getHalationAmount() > 0 ? glow(bitmap) : null;
        int[] row = new int[width];
        float[] rgb = new float[3];
        for (int y = 0; y < height; y++) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x++) {
                int color = row[x];
                rgb[0] = Color.red(color) / 255f;
                rgb[1] = Color.green(color) / 255f;
                rgb[2] = Color.blue(color) / 255f;
                if (glow != null) {
                    float strength = glow.at(x + 0.5f, y + 0.5f) * getHalationAmount();
                    for (int channel = 0; channel < 3; channel++) {
                        rgb[channel] += strength * HALATION_TINT[channel];
                    }
                }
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

    /**
     * The picture's halation before its strength: its highlight map, as {@link HalationPass}
     * renders it, then read in a disc around each of the map's texels, as {@link LookShader}
     * reads it around each pixel.
     */
    @WorkerThread
    @NonNull
    Glow glow(@NonNull Bitmap bitmap) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        float[] highlights = highlights(bitmap);
        int mapWidth = mapSize(width);
        int mapHeight = mapSize(height);
        float[] radius = halationRadius(width, height);
        float[] glow = new float[highlights.length];
        for (int my = 0; my < mapHeight; my++) {
            for (int mx = 0; mx < mapWidth; mx++) {
                // The texel's centre as a share of the picture, measured from the bottom as GL's
                // output is, so the disc's points fall where the shader's do.
                float u = (mx + 0.5f) / mapWidth;
                float v = 1 - (my + 0.5f) / mapHeight;
                glow[my * mapWidth + mx] = disc(highlights, mapWidth, mapHeight, u, v, radius);
            }
        }
        return new Glow(glow, mapWidth, mapHeight, width, height);
    }

    /**
     * The picture's highlight map: each texel the average over its {@link #HALATION_SCALE}
     * square of how far past {@link #HALATION_THRESHOLD} the picture is, each two by two pixels
     * averaged before the threshold, as the GPU's bilinear reads average them.
     */
    @WorkerThread
    @NonNull
    static float[] highlights(@NonNull Bitmap bitmap) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int mapWidth = mapSize(width);
        int mapHeight = mapSize(height);
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
        float[] map = new float[mapWidth * mapHeight];
        int half = HALATION_SCALE / 2;
        for (int my = 0; my < mapHeight; my++) {
            for (int mx = 0; mx < mapWidth; mx++) {
                float sum = 0;
                int count = 0;
                for (int qy = 0; qy < half; qy++) {
                    for (int qx = 0; qx < half; qx++) {
                        int x = Math.min(width - 1, mx * HALATION_SCALE + 2 * qx);
                        int y = Math.min(height - 1, my * HALATION_SCALE + 2 * qy);
                        int x1 = Math.min(width - 1, x + 1);
                        int y1 = Math.min(height - 1, y + 1);
                        float luma = (lumaOf(pixels[y * width + x]) + lumaOf(pixels[y * width + x1])
                                + lumaOf(pixels[y1 * width + x]) + lumaOf(pixels[y1 * width + x1]))
                                / 4;
                        sum += highlight(luma);
                        count++;
                    }
                }
                map[my * mapWidth + mx] = sum / count;
            }
        }
        return map;
    }

    /** How far past the threshold a luma is, from 0 to 1. */
    static float highlight(float luma) {
        return Math.max(0, luma - HALATION_THRESHOLD) / (1 - HALATION_THRESHOLD);
    }

    /** A highlight map's side for a picture's side: an eighth, rounded up. */
    static int mapSize(int side) {
        return Math.max(1, (side + HALATION_SCALE - 1) / HALATION_SCALE);
    }

    /**
     * How far the halation spreads across and up a picture, as shares of its width and height:
     * the same distance in pixels both ways.
     */
    @NonNull
    float[] halationRadius(int width, int height) {
        float pixels = mHalationSize * Math.min(width, height);
        return new float[] {pixels / width, pixels / height};
    }

    /**
     * The glow at a point of a highlight map: its points in a disc around the point, on a
     * golden-angle spiral, weighted towards the middle, as {@link LookShader}'s
     * {@code lookGlow} reads them.
     *
     * @param u across, as a share of the map
     * @param v up from the bottom, as a share of the map
     * @param radius the disc's radius across and up, as shares of the map
     */
    static float disc(@NonNull float[] map, int width, int height, float u, float v,
            @NonNull float[] radius) {
        float sum = 0;
        float total = 0;
        for (int i = 0; i < HALATION_TAPS; i++) {
            float r = (float) Math.sqrt((i + 0.5) / HALATION_TAPS);
            double angle = i * GOLDEN_ANGLE;
            float weight = 1 - 0.75f * r * r;
            float tapU = u + (float) Math.cos(angle) * r * radius[0];
            float tapV = v + (float) Math.sin(angle) * r * radius[1];
            sum += weight * bilinear(map, width, height, tapU * width - 0.5f,
                    (1 - tapV) * height - 0.5f);
            total += weight;
        }
        return sum / total;
    }

    /** A map read between texels, held to its edge as a GL texture clamped to its edge is. */
    static float bilinear(@NonNull float[] map, int width, int height, float x, float y) {
        x = Math.max(0, Math.min(width - 1, x));
        y = Math.max(0, Math.min(height - 1, y));
        int x0 = (int) Math.floor(x);
        int y0 = (int) Math.floor(y);
        int x1 = Math.min(width - 1, x0 + 1);
        int y1 = Math.min(height - 1, y0 + 1);
        float fx = x - x0;
        float fy = y - y0;
        float top = map[y0 * width + x0] * (1 - fx) + map[y0 * width + x1] * fx;
        float bottom = map[y1 * width + x0] * (1 - fx) + map[y1 * width + x1] * fx;
        return top * (1 - fy) + bottom * fy;
    }

    /** A picture's glow before its strength, at its map's resolution, read between texels. */
    static final class Glow {
        /** The glow at each texel, row major from the top. */
        private final float[] mMap;
        /** The map's size, in texels. */
        private final int mMapWidth;
        private final int mMapHeight;
        /** The picture's size, in pixels. */
        private final int mWidth;
        private final int mHeight;

        Glow(@NonNull float[] map, int mapWidth, int mapHeight, int width, int height) {
            mMap = map;
            mMapWidth = mapWidth;
            mMapHeight = mapHeight;
            mWidth = width;
            mHeight = height;
        }

        /** The glow at a point of the picture, in its pixels from the top left. */
        float at(float x, float y) {
            return bilinear(mMap, mMapWidth, mMapHeight, x / mWidth * mMapWidth - 0.5f,
                    y / mHeight * mMapHeight - 0.5f);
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

    /** How strong the halation is, with the intensity applied. */
    @AnyThread
    float getHalationAmount() {
        return mHalation * mIntensity;
    }

    /** How far the halation spreads, as a share of the picture's shorter side. */
    @AnyThread
    float getHalationSize() {
        return mHalationSize;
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

    /** A packed colour's brightness, from 0 to 1, by the same weights. */
    private static float lumaOf(int color) {
        return (0.299f * Color.red(color) + 0.587f * Color.green(color)
                + 0.114f * Color.blue(color)) / 255f;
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
                && Float.compare(mGrainSize, look.mGrainSize) == 0
                && Float.compare(mHalation, look.mHalation) == 0
                && Float.compare(mHalationSize, look.mHalationSize) == 0;
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(new Object[] {Arrays.hashCode(mColorMatrix), mToneCurve, mLut,
                mIntensity, mVignette, mVignetteStart, mGrain, mGrainSize, mHalation,
                mHalationSize});
    }

    @NonNull
    @Override
    public String toString() {
        return "Look{matrix=" + (mColorMatrix != null) + ", curve=" + (mToneCurve != null)
                + ", lut=" + mLut + ", intensity=" + mIntensity + ", vignette=" + mVignette
                + "@" + mVignetteStart + ", grain=" + mGrain + "@" + mGrainSize
                + ", halation=" + mHalation + "@" + mHalationSize + "}";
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
        /** How strong the halation is. */
        private float mHalation;
        /** How far the halation spreads. */
        private float mHalationSize = 0.02f;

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
            mHalation = look.mHalation;
            mHalationSize = look.mHalationSize;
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

        /**
         * Adds halation: a red-orange glow around the picture's brightest parts, as film shows
         * around lights.
         *
         * @param amount how strong it is, from none at 0 to 1, where a light at full white adds
         *     its whole tint around itself
         * @param size how far it spreads, as a share of the picture's shorter side, up to 0.1;
         *     0.02 is a soft halo round a street light
         */
        @NonNull
        public Builder setHalation(@FloatRange(from = 0, to = 1) float amount,
                @FloatRange(from = 0, to = MAX_HALATION_SIZE) float size) {
            mHalation = checked(amount, 0, 1, "Halation");
            mHalationSize = checked(size, 0, MAX_HALATION_SIZE, "Halation size");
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
