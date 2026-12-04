package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import java.util.Arrays;

/**
 * Brightens a dark picture for the library's night mode, lifts the shadows of a contrasty or dim
 * one for its HDR, and tells the two kinds of scene apart for auto.
 *
 * <p>Both work on the brightness alone and scale each pixel's red, green and blue together, so
 * colours keep their hue. A channel pushed past white is pulled back towards the pixel's own
 * brightness rather than clipped, which would shift the hue of a bright colour.</p>
 */
final class ToneMapping {
    /** The mean brightness, out of 1 as stored, that night brings a dark picture up towards. */
    static final float NIGHT_TARGET = 0.42f;

    /** The most night multiplies the darkest tones by. */
    static final float MAX_NIGHT_GAIN = 5f;

    /** Below this mean brightness, out of 1 as stored, auto takes a scene to be dark. */
    static final float DARK_SCENE = 0.2f;

    /**
     * Above this share of the picture, both clipped highlights and deep shadows make auto take a
     * scene to be one that HDR helps.
     */
    static final float CLIPPED_SHARE = 0.03f;

    /** Above this range of lighting, in stops, auto takes a scene to be one that HDR helps. */
    static final float CONTRASTY_STOPS = 6f;

    /** The range of lighting, in stops, that HDR brings a scene's down to. */
    static final float HDR_TARGET_STOPS = 4.5f;

    /**
     * The least HDR keeps of the difference in stops between two levels of lighting, so a scene
     * never goes flat.
     */
    static final float MIN_COMPRESSION = 0.55f;

    /**
     * The brightness, out of 1 as stored, at and above which HDR leaves the lighting as it was
     * taken. A scene whose brightest few percent are brighter still keeps those where they are
     * instead: HDR only ever lifts, since the frames are exposed as one picture would be and
     * their lost highlights are lost in every frame alike.
     */
    static final float HDR_WHITE = 0.9f;

    /**
     * The brightness, out of 1 as stored, that HDR brings a dim scene's middle tones up towards,
     * as a camera's own HDR brightens a dim room.
     */
    static final float HDR_KEY = 0.35f;

    /** The most HDR lifts a contrasty scene's darkest lighting by, in stops. */
    static final float MAX_CONTRAST_LIFT = 3f;

    /**
     * The most HDR lifts a dim scene's darkest lighting by, in stops: less than a contrasty
     * one's, since a dim scene's frames are noisier, and night is the mode that brightens one
     * all the way.
     */
    static final float MAX_DIM_LIFT = 2f;

    /** The longest side of the copy HDR measures the lighting on, in pixels. */
    static final int LIGHTING_SIDE = 256;

    /** How far the lighting is spread, in the lighting copy's pixels. */
    private static final float LIGHTING_SPREAD = 3f;

    /**
     * How different in stops two pixels' brightness can be and still share their lighting. An
     * edge brighter than this on one side keeps its contrast, rather than glowing.
     */
    private static final float LIGHTING_EDGE_STOPS = 1f;

    /** The gamma a stored value is raised to for the light it stands for, near enough. */
    private static final double GAMMA = 2.2;

    /**
     * The darkest light measured, so a black pixel has a finite number of stops: below the light
     * the darkest stored value but black stands for.
     */
    private static final double DARKEST = 1 / 262144.0;

    /** The stops of light below white each stored value stands for. */
    private static final float[] STOPS = new float[256];

    /** How many entries {@link #storedValue} has for each stop. */
    private static final int STEPS_PER_STOP = 64;

    /** The darkest stop {@link #storedValue} covers. */
    private static final int LOWEST_STOP = -18;

    /** The stored value for each step of light from {@link #LOWEST_STOP} up to two stops over. */
    private static final float[] STORED = new float[(2 - LOWEST_STOP) * STEPS_PER_STOP + 1];

    static {
        for (int v = 0; v < STOPS.length; v++) {
            STOPS[v] = (float) log2(Math.max(DARKEST, Math.pow(v / 255.0, GAMMA)));
        }
        for (int i = 0; i < STORED.length; i++) {
            double stops = LOWEST_STOP + i / (double) STEPS_PER_STOP;
            STORED[i] = (float) (255 * Math.pow(Math.pow(2, stops), 1 / GAMMA));
        }
    }

    private ToneMapping() {}

    /** What a picture's brightness says about its scene. */
    static final class Scene {
        /** The mean brightness, out of 1 as stored. */
        final float mean;
        /** The share of pixels at or near white. */
        final float highlights;
        /** The share of pixels at or near black. */
        final float shadows;
        /** The range of lighting between the darkest and brightest few percent, in stops. */
        final float stops;

        Scene(float mean, float highlights, float shadows, float stops) {
            this.mean = mean;
            this.highlights = highlights;
            this.shadows = shadows;
            this.stops = stops;
        }

        @NonNull
        @Override
        public String toString() {
            return String.format(java.util.Locale.US,
                    "mean %.3f, highlights %.3f, shadows %.3f, %.1f stops",
                    mean, highlights, shadows, stops);
        }
    }

    /** Measures a reduced grey copy of a picture. */
    @NonNull
    static Scene measure(@NonNull StackedFrames.Luma luma) {
        int count = luma.width * luma.height;
        if (count == 0) {
            return new Scene(0, 0, 0, 0);
        }
        int[] histogram = new int[256];
        long sum = 0;
        for (int i = 0; i < count; i++) {
            int value = luma.values[i];
            histogram[value]++;
            sum += value;
        }
        int highlights = 0;
        for (int v = 250; v < 256; v++) {
            highlights += histogram[v];
        }
        int shadows = 0;
        for (int v = 0; v <= 20; v++) {
            shadows += histogram[v];
        }
        int dark = percentile(histogram, count, 0.02f);
        int bright = percentile(histogram, count, 0.98f);
        float stops = STOPS[Math.max(bright, 1)] - STOPS[Math.max(dark, 1)];
        return new Scene(sum / (255f * count), highlights / (float) count,
                shadows / (float) count, stops);
    }

    /** The value below which a share of the pixels lie. */
    private static int percentile(@NonNull int[] histogram, int count, float share) {
        long wanted = (long) Math.ceil(share * count);
        long seen = 0;
        for (int v = 0; v < histogram.length; v++) {
            seen += histogram[v];
            if (seen >= wanted) {
                return v;
            }
        }
        return histogram.length - 1;
    }

    /**
     * The mode auto takes a scene in: night for a dark one, HDR for one whose highlights and
     * shadows are both lost, or one with a wide range of light, and otherwise none, which still
     * has the frames averaged.
     */
    @CameraView.PhotoMode
    static int chooseForAuto(@NonNull Scene scene) {
        if (scene.mean < DARK_SCENE) {
            return CameraView.PhotoMode.NIGHT;
        }
        if ((scene.highlights > CLIPPED_SHARE && scene.shadows > CLIPPED_SHARE)
                || scene.stops > CONTRASTY_STOPS) {
            return CameraView.PhotoMode.HDR;
        }
        return CameraView.PhotoMode.NONE;
    }

    /**
     * How much night lifts a scene's darkest tones: enough to bring its mean up to
     * {@link #NIGHT_TARGET}, between 1 and {@link #MAX_NIGHT_GAIN}.
     */
    static float nightGain(@NonNull Scene scene) {
        // The curve's slope at black is the gain, and at the mean it is less, so the gain is
        // chosen for the curve to carry the mean to the target.
        float mean = Math.max(scene.mean, 1 / 255f);
        if (mean >= NIGHT_TARGET) {
            return 1f;
        }
        float gain = NIGHT_TARGET * (1 - mean) / (mean * (1 - NIGHT_TARGET));
        return Math.max(1f, Math.min(MAX_NIGHT_GAIN, gain));
    }

    /**
     * Night's curve: steep in the shadows, flattening towards white, which it never passes, so
     * highlights already there stay.
     */
    static float nightCurve(float value, float gain) {
        return value * gain / (1 + (gain - 1) * value);
    }

    /** Brightens packed ARGB pixels in place along {@link #nightCurve}. */
    static void brighten(@NonNull int[] argb, int offset, int count, float gain) {
        if (gain <= 1f) {
            return;
        }
        float[] scale = new float[256];
        for (int v = 1; v < 256; v++) {
            scale[v] = 255 * nightCurve(v / 255f, gain) / v;
        }
        // Black has no colour to scale; its lift is grey.
        float lifted = 255 * nightCurve(1 / 255f, gain);
        for (int i = offset; i < offset + count; i++) {
            int luma = StackedFrames.luma(argb[i]);
            argb[i] = luma == 0 ? grey(argb[i], lifted) : scale(argb[i], scale[luma], luma);
        }
    }

    /**
     * Evens out the lighting of a picture, for HDR: its dark parts brought up towards its bright
     * ones, with the detail on top of each kept.
     *
     * <p>The lighting is measured on a reduced copy, smoothed only between pixels of similar
     * brightness, so a hard edge between light and shade keeps its contrast instead of getting a
     * glow along it. Each full-size pixel is then multiplied by its lighting's lift: the most,
     * {@link #getShadowLift}, at the darkest lighting, falling in stops to none at the bright
     * end. Nothing is ever darkened, so the picture is never darker than its frames.</p>
     *
     * <p>The lift is what it takes to bring a contrasty scene's range down to
     * {@link #HDR_TARGET_STOPS}, or a dim scene's middle tones up towards {@link #HDR_KEY},
     * whichever is more, each up to its most: {@link #MAX_CONTRAST_LIFT} and
     * {@link #MAX_DIM_LIFT}.</p>
     */
    static final class LocalToneMap {
        /** The width of the lighting copy. */
        private final int mWidth;
        /** The height of the lighting copy. */
        private final int mHeight;
        /** The lighting of each of the copy's pixels, in stops. */
        private final float[] mLighting;
        /** The lighting at and above which nothing is lifted, in stops: see {@link #HDR_WHITE}. */
        private final float mBrightEnd;
        /** The lighting at and below which the whole lift applies, in stops. */
        private final float mDarkEnd;
        /** How many stops the lighting at {@link #mDarkEnd} is lifted by. */
        private final float mLift;

        /**
         * @param reduced a reduced grey copy of the picture, at least {@link #LIGHTING_SIDE} on
         *     its longer side or as large as the picture is
         */
        LocalToneMap(@NonNull StackedFrames.Luma reduced) {
            StackedFrames.Luma small = reduced;
            while (Math.max(small.width, small.height) >= 2 * LIGHTING_SIDE) {
                small = StackedFrames.half(small);
            }
            mWidth = small.width;
            mHeight = small.height;
            float[] stops = new float[mWidth * mHeight];
            for (int i = 0; i < stops.length; i++) {
                stops[i] = STOPS[small.values[i]];
            }
            mLighting = smooth(stops, mWidth, mHeight);
            float[] sorted = mLighting.clone();
            Arrays.sort(sorted);
            float low = sorted[(int) (0.02f * (sorted.length - 1))];
            float middle = sorted[(sorted.length - 1) / 2];
            float high = sorted[(int) (0.98f * (sorted.length - 1))];
            mBrightEnd = Math.max(high, storedStops(HDR_WHITE));
            mDarkEnd = Math.min(low, mBrightEnd - 1);
            float contrasty = Math.min(MAX_CONTRAST_LIFT, high - low - HDR_TARGET_STOPS);
            float dim = Math.min(MAX_DIM_LIFT, storedStops(HDR_KEY) - middle);
            float lift = Math.max(0, Math.max(contrasty, dim));
            // The lift falls by this much over the lighting's span, which is what the difference
            // between two levels of lighting loses, so it is held to MIN_COMPRESSION.
            mLift = Math.min(lift, (1 - MIN_COMPRESSION) * (mBrightEnd - mDarkEnd));
        }

        /** How many stops the darkest lighting is lifted by: 0 for a scene left as it is. */
        float getShadowLift() {
            return mLift;
        }

        /** How many stops lighting of the given stops is lifted by, never less than 0. */
        @VisibleForTesting
        float lift(float lighting) {
            if (lighting >= mBrightEnd) {
                return 0;
            }
            if (lighting <= mDarkEnd) {
                return mLift;
            }
            return mLift * (mBrightEnd - lighting) / (mBrightEnd - mDarkEnd);
        }

        /**
         * Tone-maps rows of the full-size picture in place.
         *
         * @param argb the rows, packed ARGB, {@code width} to a row
         * @param top the first row's place in the whole picture
         * @param height the whole picture's height
         */
        void apply(@NonNull int[] argb, int width, int top, int rows, int height) {
            if (mLift <= 0) {
                return;
            }
            float scaleX = mWidth / (float) width;
            float scaleY = mHeight / (float) height;
            for (int row = 0; row < rows; row++) {
                float sy = (top + row + 0.5f) * scaleY - 0.5f;
                for (int x = 0; x < width; x++) {
                    int i = row * width + x;
                    int pixel = argb[i];
                    int luma = StackedFrames.luma(pixel);
                    float lighting = sample((x + 0.5f) * scaleX - 0.5f, sy);
                    float stored = storedValue(STOPS[luma] + lift(lighting));
                    argb[i] = luma == 0 ? grey(pixel, stored) : scale(pixel, stored / luma, luma);
                }
            }
        }

        /** The lighting at a point of the copy, between its pixels. */
        private float sample(float x, float y) {
            x = Math.max(0, Math.min(mWidth - 1, x));
            y = Math.max(0, Math.min(mHeight - 1, y));
            int x0 = (int) x;
            int y0 = (int) y;
            int x1 = Math.min(mWidth - 1, x0 + 1);
            int y1 = Math.min(mHeight - 1, y0 + 1);
            float fx = x - x0;
            float fy = y - y0;
            float top = mLighting[y0 * mWidth + x0] * (1 - fx) + mLighting[y0 * mWidth + x1] * fx;
            float bottom = mLighting[y1 * mWidth + x0] * (1 - fx)
                    + mLighting[y1 * mWidth + x1] * fx;
            return top * (1 - fy) + bottom * fy;
        }

        /**
         * Spreads each pixel's light over its neighbours of similar brightness: a bilateral
         * filter, whose weights fall off with distance and with difference in stops.
         */
        @NonNull
        private static float[] smooth(@NonNull float[] stops, int width, int height) {
            int radius = (int) Math.ceil(2 * LIGHTING_SPREAD);
            float[] spatial = new float[radius + 1];
            for (int d = 0; d <= radius; d++) {
                spatial[d] = (float) Math.exp(-(d * d) / (2 * LIGHTING_SPREAD * LIGHTING_SPREAD));
            }
            float[] out = new float[stops.length];
            // The weight by difference in stops, looked up in steps of a sixty-fourth of a stop,
            // since it is asked of every pair of neighbours.
            float edge = 2 * LIGHTING_EDGE_STOPS * LIGHTING_EDGE_STOPS;
            float[] similar = new float[(-LOWEST_STOP + 2) * STEPS_PER_STOP + 1];
            for (int i = 0; i < similar.length; i++) {
                float difference = i / (float) STEPS_PER_STOP;
                similar[i] = (float) Math.exp(-difference * difference / edge);
            }
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    float centre = stops[y * width + x];
                    float sum = 0;
                    float weights = 0;
                    for (int ny = Math.max(0, y - radius); ny <= Math.min(height - 1, y + radius);
                            ny++) {
                        float wy = spatial[Math.abs(ny - y)];
                        for (int nx = Math.max(0, x - radius);
                                nx <= Math.min(width - 1, x + radius); nx++) {
                            float value = stops[ny * width + nx];
                            int step = Math.min(similar.length - 1,
                                    (int) (Math.abs(value - centre) * STEPS_PER_STOP + 0.5f));
                            float weight = wy * spatial[Math.abs(nx - x)] * similar[step];
                            sum += weight * value;
                            weights += weight;
                        }
                    }
                    out[y * width + x] = sum / weights;
                }
            }
            return out;
        }
    }

    /** The stored value, out of 255 and possibly past it, for a light in stops below white. */
    @VisibleForTesting
    static float storedValue(float stops) {
        float position = (stops - LOWEST_STOP) * STEPS_PER_STOP;
        if (position <= 0) {
            return STORED[0];
        }
        if (position >= STORED.length - 1) {
            return STORED[STORED.length - 1];
        }
        int below = (int) position;
        float fraction = position - below;
        return STORED[below] * (1 - fraction) + STORED[below + 1] * fraction;
    }

    /** The light a stored brightness, out of 1, stands for, in stops below white. */
    private static float storedStops(float stored) {
        return (float) (GAMMA * log2(stored));
    }

    /** The light a stored value stands for, in stops below white. */
    @VisibleForTesting
    static float stops(int stored) {
        return STOPS[Math.max(0, Math.min(255, stored))];
    }

    /**
     * Scales a pixel's channels together to a new brightness, pulling any channel past white
     * back towards the pixel's grey so the hue holds.
     *
     * @param factor what the brightness is multiplied by
     * @param luma the pixel's brightness now, above 0
     */
    private static int scale(int pixel, float factor, int luma) {
        float target = Math.min(255f, luma * factor);
        float r = ((pixel >> 16) & 0xFF) * factor;
        float g = ((pixel >> 8) & 0xFF) * factor;
        float b = (pixel & 0xFF) * factor;
        float max = Math.max(r, Math.max(g, b));
        if (max > 255f) {
            // Moves each channel towards the target grey by the share that brings the largest
            // back to white.
            float share = max - target <= 0 ? 1f : (255f - target) / (max - target);
            r = target + (r - target) * share;
            g = target + (g - target) * share;
            b = target + (b - target) * share;
        }
        return (pixel & 0xFF000000) | (channel(r) << 16) | (channel(g) << 8) | channel(b);
    }

    /** A black pixel brought up to a grey of the given brightness. */
    private static int grey(int pixel, float value) {
        int v = channel(value);
        return (pixel & 0xFF000000) | (v << 16) | (v << 8) | v;
    }

    private static int channel(float value) {
        return Math.max(0, Math.min(255, Math.round(value)));
    }

    private static double log2(double value) {
        return Math.log(value) / Math.log(2);
    }
}
