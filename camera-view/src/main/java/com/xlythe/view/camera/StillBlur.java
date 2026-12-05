package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

/**
 * Blurs the background of a picture behind a segmentation mask, for background blur where the
 * camera has no blur of its own and its frames cannot be drawn live.
 *
 * <p>It matches the library's live blur: the picture is shrunk to {@link #REDUCED_SHORT_SIDE}
 * pixels across its shorter side, blurred there across and down, and stretched back behind the
 * subject, so the blur is the same share of the picture whatever its size. The mask fades from
 * background to subject between {@link #BACKGROUND_EDGE} and {@link #SUBJECT_EDGE}.</p>
 */
final class StillBlur {
    /** The shorter side of the reduced copy the background is blurred at, in pixels. */
    static final int REDUCED_SHORT_SIDE = 96;

    /** How many reduced pixels the blur reaches to either side of each one. */
    static final int BLUR_RADIUS = 6;

    /** Below this confidence a mask sample is background, drawn fully blurred. */
    static final float BACKGROUND_EDGE = 0.25f;

    /** Above this confidence a mask sample is subject, drawn fully sharp. */
    static final float SUBJECT_EDGE = 0.75f;

    private StillBlur() {}

    /**
     * The size of the reduced copy for a picture, as {width, height}: {@link #REDUCED_SHORT_SIDE}
     * across the shorter side, in the picture's shape.
     */
    @NonNull
    static int[] reducedSize(int width, int height) {
        int shortSide = Math.max(1, Math.min(width, height));
        if (shortSide <= REDUCED_SHORT_SIDE) {
            return new int[] {Math.max(1, width), Math.max(1, height)};
        }
        float scale = REDUCED_SHORT_SIDE / (float) shortSide;
        return new int[] {Math.max(1, Math.round(width * scale)),
                Math.max(1, Math.round(height * scale))};
    }

    /** Blurs a reduced copy, packed ARGB, across and then down, into a new array. */
    @NonNull
    static int[] blur(@NonNull int[] argb, int width, int height) {
        float[] weights = gaussian(BLUR_RADIUS, BLUR_RADIUS / 2f);
        int[] across = new int[argb.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                across[y * width + x] = weighted(argb, width, height, x, y, 1, 0, weights);
            }
        }
        int[] out = new int[argb.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                out[y * width + x] = weighted(across, width, height, x, y, 0, 1, weights);
            }
        }
        return out;
    }

    /** The weighted mean of the pixels along one direction from a pixel, clamped at the edges. */
    private static int weighted(@NonNull int[] argb, int width, int height, int x, int y,
            int stepX, int stepY, @NonNull float[] weights) {
        float r = 0;
        float g = 0;
        float b = 0;
        for (int d = -BLUR_RADIUS; d <= BLUR_RADIUS; d++) {
            int nx = Math.max(0, Math.min(width - 1, x + d * stepX));
            int ny = Math.max(0, Math.min(height - 1, y + d * stepY));
            int pixel = argb[ny * width + nx];
            float w = weights[Math.abs(d)];
            r += w * ((pixel >> 16) & 0xFF);
            g += w * ((pixel >> 8) & 0xFF);
            b += w * (pixel & 0xFF);
        }
        return 0xFF000000 | (channel(r) << 16) | (channel(g) << 8) | channel(b);
    }

    /**
     * A gaussian's weights from its centre out to {@code radius}, normalised so the centre plus
     * twice every other weight is one, which keeps a blurred picture as bright as it was.
     */
    @VisibleForTesting
    @NonNull
    static float[] gaussian(int radius, float sigma) {
        float[] weights = new float[radius + 1];
        float total = 0;
        for (int i = 0; i <= radius; i++) {
            weights[i] = (float) Math.exp(-(i * i) / (2f * sigma * sigma));
            total += i == 0 ? weights[i] : 2f * weights[i];
        }
        for (int i = 0; i <= radius; i++) {
            weights[i] /= total;
        }
        return weights;
    }

    /** A mask of how confident a segmenter is that each pixel is the subject, from 0 to 1. */
    static final class Mask {
        /** Its width, in the upright picture's shape. */
        final int width;
        /** Its height, in the upright picture's shape. */
        final int height;
        /** Its confidences, row by row. */
        final float[] confidence;
        /** How the stored picture turns to be upright, as an Exif orientation. */
        final int orientation;

        /**
         * @param orientation the Exif orientation of the picture the mask covers: the mask is
         *     of the picture upright, as the segmenter saw it
         */
        Mask(int width, int height, @NonNull float[] confidence, int orientation) {
            if (confidence.length < width * height) {
                throw new IllegalArgumentException("Too few values for " + width + "x" + height);
            }
            this.width = width;
            this.height = height;
            this.confidence = confidence;
            this.orientation = orientation;
        }

        /** The confidence at a point of the stored picture, given as a share of each side. */
        float at(float u, float v) {
            float[] upright = PictureOrientation.toUpright(orientation, u, v);
            float x = Math.max(0, Math.min(width - 1, upright[0] * width - 0.5f));
            float y = Math.max(0, Math.min(height - 1, upright[1] * height - 0.5f));
            int x0 = (int) x;
            int y0 = (int) y;
            int x1 = Math.min(width - 1, x0 + 1);
            int y1 = Math.min(height - 1, y0 + 1);
            float fx = x - x0;
            float fy = y - y0;
            float top = confidence[y0 * width + x0] * (1 - fx) + confidence[y0 * width + x1] * fx;
            float bottom = confidence[y1 * width + x0] * (1 - fx)
                    + confidence[y1 * width + x1] * fx;
            return top * (1 - fy) + bottom * fy;
        }
    }

    /**
     * Draws rows of the picture over the blurred copy wherever the mask says subject, in place.
     *
     * @param argb the rows, packed ARGB, {@code width} to a row
     * @param top the first row's place in the picture
     * @param height the picture's height
     * @param blurred the blurred reduced copy, packed ARGB
     */
    static void composite(@NonNull int[] argb, int width, int top, int rows, int height,
            @NonNull int[] blurred, int blurredWidth, int blurredHeight, @NonNull Mask mask) {
        for (int row = 0; row < rows; row++) {
            float v = (top + row + 0.5f) / height;
            for (int x = 0; x < width; x++) {
                float u = (x + 0.5f) / width;
                float subject = smoothstep(BACKGROUND_EDGE, SUBJECT_EDGE, mask.at(u, v));
                if (subject >= 1f) {
                    continue;
                }
                int i = row * width + x;
                int background = sample(blurred, blurredWidth, blurredHeight, u, v);
                argb[i] = mix(background, argb[i], subject);
            }
        }
    }

    /** The reduced copy at a point, given as a share of each side, between its pixels. */
    private static int sample(@NonNull int[] argb, int width, int height, float u, float v) {
        float x = Math.max(0, Math.min(width - 1, u * width - 0.5f));
        float y = Math.max(0, Math.min(height - 1, v * height - 0.5f));
        int x0 = (int) x;
        int y0 = (int) y;
        int x1 = Math.min(width - 1, x0 + 1);
        int y1 = Math.min(height - 1, y0 + 1);
        float fx = x - x0;
        float fy = y - y0;
        int top = mix(argb[y0 * width + x0], argb[y0 * width + x1], fx);
        int bottom = mix(argb[y1 * width + x0], argb[y1 * width + x1], fx);
        return mix(top, bottom, fy);
    }

    /** {@code from} moved {@code amount} of the way to {@code to}, channel by channel. */
    private static int mix(int from, int to, float amount) {
        int r = channel(((from >> 16) & 0xFF) * (1 - amount) + ((to >> 16) & 0xFF) * amount);
        int g = channel(((from >> 8) & 0xFF) * (1 - amount) + ((to >> 8) & 0xFF) * amount);
        int b = channel((from & 0xFF) * (1 - amount) + (to & 0xFF) * amount);
        return (to & 0xFF000000) | (r << 16) | (g << 8) | b;
    }

    @VisibleForTesting
    static float smoothstep(float edge0, float edge1, float value) {
        float t = Math.max(0, Math.min(1, (value - edge0) / (edge1 - edge0)));
        return t * t * (3 - 2 * t);
    }

    private static int channel(float value) {
        return Math.max(0, Math.min(255, Math.round(value)));
    }
}
