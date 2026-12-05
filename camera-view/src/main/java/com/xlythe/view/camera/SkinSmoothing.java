package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

/**
 * Smooths the skin of the faces in a picture, for face retouch where the camera has no retouch of
 * its own.
 *
 * <p>Each face is an ellipse, found by its eyes. Inside it, skin-coloured pixels are blended
 * towards an edge-preserving smoothing of themselves: a guided filter, which flattens the small
 * variations of pores and blemishes and keeps the larger ones of the eyes, brows, lips and the
 * face's own outline. The ellipse's rim and the skin test both fade in, so nothing has a hard
 * edge, and part of the skin's own texture is kept so a face does not look painted.</p>
 */
final class SkinSmoothing {
    /** How much of the smoothing a face gets, where it is skin and inside the ellipse. */
    static final float STRENGTH = 0.75f;

    /**
     * How much variation the smoothing keeps, as a variance in values out of 255: a patch
     * varying less than this is flattened, and one varying more, such as an eye, is kept.
     */
    static final float FLATTEN_VARIANCE = 180f;

    /** The face's half-width, in eye distances. */
    static final float HALF_WIDTH = 1.25f;

    /** The face's half-height, in eye distances. */
    static final float HALF_HEIGHT = 1.7f;

    /** How far below the eyes the face's centre is, in eye distances. */
    static final float CENTRE_BELOW_EYES = 0.45f;

    /** Within this share of the ellipse's size the face gets the smoothing in full. */
    private static final float INNER = 0.75f;

    private SkinSmoothing() {}

    /** One face, found by its eyes, in the picture's own pixels. */
    static final class Face {
        /** The point between the eyes, across. */
        final float eyesX;
        /** The point between the eyes, down. */
        final float eyesY;
        /** The distance between the eyes. */
        final float eyeDistance;
        /** The way down the face, in degrees clockwise from the picture's own down. */
        final int downDegrees;

        /**
         * @param downDegrees the way down the face, in the picture as stored: 0 for a face the
         *     right way up there, 90 for one whose chin points left, and so on
         */
        Face(float eyesX, float eyesY, float eyeDistance, int downDegrees) {
            this.eyesX = eyesX;
            this.eyesY = eyesY;
            this.eyeDistance = eyeDistance;
            this.downDegrees = ((downDegrees % 360) + 360) % 360;
        }

        /** The centre of the face's ellipse, which is below the eyes, as {x, y}. */
        @NonNull
        float[] centre() {
            float below = CENTRE_BELOW_EYES * eyeDistance;
            switch (downDegrees) {
                case 90:
                    return new float[] {eyesX - below, eyesY};
                case 180:
                    return new float[] {eyesX, eyesY - below};
                case 270:
                    return new float[] {eyesX + below, eyesY};
                case 0:
                default:
                    return new float[] {eyesX, eyesY + below};
            }
        }

        /** The ellipse's half-size across and down the picture, as {x, y}. */
        @NonNull
        float[] radii() {
            float across = HALF_WIDTH * eyeDistance;
            float down = HALF_HEIGHT * eyeDistance;
            return downDegrees == 90 || downDegrees == 270
                    ? new float[] {down, across} : new float[] {across, down};
        }

        /** The rectangle the ellipse fits in, as {left, top, right, bottom}, unclipped. */
        @NonNull
        int[] bounds() {
            float[] centre = centre();
            float[] radii = radii();
            return new int[] {
                    (int) Math.floor(centre[0] - radii[0]), (int) Math.floor(centre[1] - radii[1]),
                    (int) Math.ceil(centre[0] + radii[0]), (int) Math.ceil(centre[1] + radii[1]),
            };
        }
    }

    /**
     * Smooths one face in a region of a picture, in place.
     *
     * @param argb the region's pixels, packed ARGB, {@code width} to a row
     * @param left the region's left edge in the picture
     * @param top the region's top edge in the picture
     * @param face the face, in the picture's pixels
     */
    static void smooth(@NonNull int[] argb, int width, int height, int left, int top,
            @NonNull Face face) {
        int radius = Math.max(2, Math.round(face.eyeDistance / 12f));
        float[][] smoothed = new float[3][];
        for (int channel = 0; channel < 3; channel++) {
            smoothed[channel] = guidedFilter(channelOf(argb, channel), width, height, radius,
                    FLATTEN_VARIANCE);
        }
        float[] centre = face.centre();
        float[] radii = face.radii();
        for (int y = 0; y < height; y++) {
            float dy = (top + y + 0.5f - centre[1]) / radii[1];
            for (int x = 0; x < width; x++) {
                float dx = (left + x + 0.5f - centre[0]) / radii[0];
                float inside = ellipseWeight(dx * dx + dy * dy);
                if (inside <= 0) {
                    continue;
                }
                int i = y * width + x;
                int pixel = argb[i];
                float amount = STRENGTH * inside * skinWeight(pixel);
                if (amount <= 0) {
                    continue;
                }
                int r = blend((pixel >> 16) & 0xFF, smoothed[0][i], amount);
                int g = blend((pixel >> 8) & 0xFF, smoothed[1][i], amount);
                int b = blend(pixel & 0xFF, smoothed[2][i], amount);
                argb[i] = (pixel & 0xFF000000) | (r << 16) | (g << 8) | b;
            }
        }
    }

    /**
     * How much a point gets the smoothing, from its squared distance from the ellipse's centre
     * in radii: in full within {@link #INNER}, fading to nothing at the rim.
     */
    @VisibleForTesting
    static float ellipseWeight(float squaredDistance) {
        float distance = (float) Math.sqrt(squaredDistance);
        if (distance <= INNER) {
            return 1f;
        }
        if (distance >= 1f) {
            return 0f;
        }
        float t = (1f - distance) / (1f - INNER);
        return t * t * (3 - 2 * t);
    }

    /**
     * How much a colour is skin, from 0 to 1, by where it falls in YCbCr: the range skin of every
     * tone falls in, with soft edges so a blush or a shadow is not cut out.
     */
    @VisibleForTesting
    static float skinWeight(int pixel) {
        int r = (pixel >> 16) & 0xFF;
        int g = (pixel >> 8) & 0xFF;
        int b = pixel & 0xFF;
        float cb = 128 - 0.168736f * r - 0.331264f * g + 0.5f * b;
        float cr = 128 + 0.5f * r - 0.418688f * g - 0.081312f * b;
        return band(cb, 77, 127, 8) * band(cr, 133, 173, 8);
    }

    /** 1 inside [low, high], fading to 0 over {@code soft} either side. */
    private static float band(float value, float low, float high, float soft) {
        if (value >= low && value <= high) {
            return 1f;
        }
        float outside = value < low ? low - value : value - high;
        return outside >= soft ? 0f : 1f - outside / soft;
    }

    /** One channel of packed ARGB pixels, 0 to 255. */
    @NonNull
    private static float[] channelOf(@NonNull int[] argb, int channel) {
        int shift = 16 - 8 * channel;
        float[] values = new float[argb.length];
        for (int i = 0; i < argb.length; i++) {
            values[i] = (argb[i] >> shift) & 0xFF;
        }
        return values;
    }

    /**
     * A guided filter of a channel by itself: within each window, the channel is fitted by a
     * straight line through its own values, flattened where the window varies less than
     * {@code epsilon} and kept where it varies more. He, Sun and Tang, 2010.
     */
    @VisibleForTesting
    @NonNull
    static float[] guidedFilter(@NonNull float[] values, int width, int height, int radius,
            float epsilon) {
        float[] mean = boxMean(values, width, height, radius);
        float[] squares = new float[values.length];
        for (int i = 0; i < values.length; i++) {
            squares[i] = values[i] * values[i];
        }
        float[] meanOfSquares = boxMean(squares, width, height, radius);
        float[] a = new float[values.length];
        float[] b = new float[values.length];
        for (int i = 0; i < values.length; i++) {
            float variance = Math.max(0, meanOfSquares[i] - mean[i] * mean[i]);
            a[i] = variance / (variance + epsilon);
            b[i] = mean[i] - a[i] * mean[i];
        }
        float[] meanA = boxMean(a, width, height, radius);
        float[] meanB = boxMean(b, width, height, radius);
        float[] out = new float[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = meanA[i] * values[i] + meanB[i];
        }
        return out;
    }

    /** The mean over a square window around each value, shrunk at the edges to what is there. */
    @NonNull
    private static float[] boxMean(@NonNull float[] values, int width, int height, int radius) {
        // Summed tables, in doubles so a large region keeps its precision.
        double[] table = new double[(width + 1) * (height + 1)];
        for (int y = 0; y < height; y++) {
            double row = 0;
            for (int x = 0; x < width; x++) {
                row += values[y * width + x];
                table[(y + 1) * (width + 1) + x + 1] = table[y * (width + 1) + x + 1] + row;
            }
        }
        float[] out = new float[values.length];
        for (int y = 0; y < height; y++) {
            int y0 = Math.max(0, y - radius);
            int y1 = Math.min(height, y + radius + 1);
            for (int x = 0; x < width; x++) {
                int x0 = Math.max(0, x - radius);
                int x1 = Math.min(width, x + radius + 1);
                double sum = table[y1 * (width + 1) + x1] - table[y0 * (width + 1) + x1]
                        - table[y1 * (width + 1) + x0] + table[y0 * (width + 1) + x0];
                out[y * width + x] = (float) (sum / ((x1 - x0) * (y1 - y0)));
            }
        }
        return out;
    }

    private static int blend(int original, float smoothed, float amount) {
        float value = original + (smoothed - original) * amount;
        return Math.max(0, Math.min(255, Math.round(value)));
    }
}
