package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

/**
 * Lines several pictures of one scene up and averages them, for the photo modes the library takes
 * as a burst where the camera has no mode of its own: night, HDR and auto.
 *
 * <p>Averaging frames cuts the noise by the square root of their number, which is what lets a
 * dark scene be brightened without the grain coming up with it. The hand moves between frames,
 * so each is first lined up with the sharpest, by a translation found on reduced grey copies and
 * then refined on a full-size crop. Anything that moved on its own, such as a passer-by, differs
 * from the reference there, and those pixels are left to the reference rather than smeared.</p>
 *
 * <p>Everything here works on packed ARGB pixels and plain arrays, so it is the same on every
 * backend and every API level.</p>
 */
final class StackedFrames {
    /** The longest side of the reduced grey copies frames are lined up on, in pixels. */
    static final int ALIGN_SIDE = 512;

    /** How far a frame may have moved from the reference, in reduced pixels, and be lined up. */
    static final int MAX_SHIFT = 32;

    /**
     * The side of the full-size crop a shift is refined on, in pixels. Large enough to hold
     * detail to line up, small enough to search quickly.
     */
    static final int REFINE_SIDE = 384;

    /**
     * Below this difference between a frame's local brightness and the reference's, out of 255,
     * the frame's pixel counts in full. Local means of 3x3 pixels are compared, so the sensor's
     * own noise, which is uncorrelated from pixel to pixel, rarely reaches it.
     */
    static final int AGREE = 8;

    /** At or above this difference, the frame's pixel is left out as something that moved. */
    static final int DISAGREE = 24;

    /** The weight a frame's pixel counts for in full; the reference always counts for this. */
    static final int FULL_WEIGHT = 16;

    private StackedFrames() {}

    /** A grey copy of a picture, one byte-sized value per pixel. */
    static final class Luma {
        /** Its width in pixels. */
        final int width;
        /** Its height in pixels. */
        final int height;
        /** Its values, 0 to 255, row by row. */
        final int[] values;

        Luma(int width, int height, @NonNull int[] values) {
            if (values.length < width * height) {
                throw new IllegalArgumentException("Too few values for " + width + "x" + height);
            }
            this.width = width;
            this.height = height;
            this.values = values;
        }

        /** The value at a pixel, which has to be inside. */
        int at(int x, int y) {
            return values[y * width + x];
        }
    }

    /** The brightness of a packed ARGB pixel, 0 to 255, weighted as the eye weights colour. */
    static int luma(int argb) {
        int r = (argb >> 16) & 0xFF;
        int g = (argb >> 8) & 0xFF;
        int b = argb & 0xFF;
        return (77 * r + 150 * g + 29 * b) >> 8;
    }

    /** The grey copy of packed ARGB pixels. */
    @NonNull
    static Luma luma(@NonNull int[] argb, int width, int height) {
        int[] values = new int[width * height];
        for (int i = 0; i < values.length; i++) {
            values[i] = luma(argb[i]);
        }
        return new Luma(width, height, values);
    }

    /** A copy half the size each way, each pixel the mean of the four it covers. */
    @NonNull
    static Luma half(@NonNull Luma luma) {
        int width = Math.max(1, luma.width / 2);
        int height = Math.max(1, luma.height / 2);
        int[] values = new int[width * height];
        for (int y = 0; y < height; y++) {
            int y0 = Math.min(luma.height - 1, 2 * y);
            int y1 = Math.min(luma.height - 1, 2 * y + 1);
            for (int x = 0; x < width; x++) {
                int x0 = Math.min(luma.width - 1, 2 * x);
                int x1 = Math.min(luma.width - 1, 2 * x + 1);
                values[y * width + x] = (luma.at(x0, y0) + luma.at(x1, y0) + luma.at(x0, y1)
                        + luma.at(x1, y1) + 2) / 4;
            }
        }
        return new Luma(width, height, values);
    }

    /**
     * How much fine detail a picture holds: the mean squared difference between neighbours. A
     * frame the hand shook during is softer, and scores lower.
     */
    static double sharpness(@NonNull Luma luma) {
        long sum = 0;
        long count = 0;
        for (int y = 0; y + 1 < luma.height; y++) {
            for (int x = 0; x + 1 < luma.width; x++) {
                int here = luma.at(x, y);
                int across = luma.at(x + 1, y) - here;
                int down = luma.at(x, y + 1) - here;
                sum += across * across + down * down;
                count++;
            }
        }
        return count == 0 ? 0 : sum / (double) count;
    }

    /** The index of the sharpest of the copies, which the others are lined up with. */
    static int sharpest(@NonNull Luma[] frames) {
        int best = 0;
        double bestScore = -1;
        for (int i = 0; i < frames.length; i++) {
            double score = sharpness(frames[i]);
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        return best;
    }

    /**
     * How far a frame has moved from the reference, as the {dx, dy} for which the frame's pixel
     * at (x + dx, y + dy) shows what the reference's at (x, y) does. Searched coarse to fine,
     * over halved copies, so a large shift costs little more than a small one.
     *
     * @param maxShift how far to look, in the copies' pixels
     */
    @NonNull
    static int[] shift(@NonNull Luma reference, @NonNull Luma frame, int maxShift) {
        if (reference.width != frame.width || reference.height != frame.height) {
            throw new IllegalArgumentException("Frames of different sizes cannot be lined up");
        }
        if (maxShift <= 2 || Math.min(reference.width, reference.height) < 32) {
            return search(reference, frame, 0, 0, Math.max(0, maxShift), 1);
        }
        int[] coarse = shift(half(reference), half(frame), maxShift / 2);
        return search(reference, frame, 2 * coarse[0], 2 * coarse[1], 2, 1);
    }

    /**
     * The shift within {@code range} of a guess for which the two copies differ least, comparing
     * the reference with the frame moved by {@code offset + shift}. Ties go to the smaller shift,
     * so a featureless scene stays where it is.
     *
     * @param step how many pixels apart the compared pixels are, to search faster
     */
    @NonNull
    static int[] search(@NonNull Luma reference, @NonNull Luma frame, int offsetX, int offsetY,
            int range, int step) {
        int bestX = offsetX;
        int bestY = offsetY;
        double bestCost = Double.MAX_VALUE;
        int bestDistance = Integer.MAX_VALUE;
        for (int dy = -range; dy <= range; dy++) {
            for (int dx = -range; dx <= range; dx++) {
                double cost = difference(reference, frame, offsetX + dx, offsetY + dy, step);
                int distance = Math.abs(offsetX + dx) + Math.abs(offsetY + dy);
                if (cost < bestCost - 1e-9 || (Math.abs(cost - bestCost) <= 1e-9
                        && distance < bestDistance)) {
                    bestCost = cost;
                    bestDistance = distance;
                    bestX = offsetX + dx;
                    bestY = offsetY + dy;
                }
            }
        }
        return new int[] {bestX, bestY};
    }

    /**
     * The mean absolute difference between the reference and the frame moved by (dx, dy), over
     * the part they share, or the largest difference there is when they share too little to say.
     */
    @VisibleForTesting
    static double difference(@NonNull Luma reference, @NonNull Luma frame, int dx, int dy,
            int step) {
        int x0 = Math.max(0, -dx);
        int y0 = Math.max(0, -dy);
        int x1 = Math.min(reference.width, frame.width - dx);
        int y1 = Math.min(reference.height, frame.height - dy);
        // A quarter of the picture each way at least, or a shift to the edge wins on a sliver.
        if (x1 - x0 < reference.width / 2 || y1 - y0 < reference.height / 2) {
            return 255;
        }
        long sum = 0;
        long count = 0;
        for (int y = y0; y < y1; y += step) {
            int referenceRow = y * reference.width;
            int frameRow = (y + dy) * frame.width + dx;
            for (int x = x0; x < x1; x += step) {
                sum += Math.abs(reference.values[referenceRow + x] - frame.values[frameRow + x]);
                count++;
            }
        }
        return count == 0 ? 255 : sum / (double) count;
    }

    /**
     * Where to refine a shift on the full-size pictures: a {@link #REFINE_SIDE} square around the
     * reduced copy's most detailed block, in full-size pixels, as {left, top, width, height}.
     *
     * @param scale how many full-size pixels each reduced one stands for
     */
    @NonNull
    static int[] refineRegion(@NonNull Luma reduced, float scale, int fullWidth, int fullHeight) {
        int side = Math.min(REFINE_SIDE, Math.min(fullWidth, fullHeight));
        int block = Math.max(2, Math.round(side / scale));
        int bestX = (reduced.width - block) / 2;
        int bestY = (reduced.height - block) / 2;
        double bestScore = -1;
        int stride = Math.max(1, block / 2);
        for (int top = 0; top + block <= reduced.height; top += stride) {
            for (int left = 0; left + block <= reduced.width; left += stride) {
                double score = blockSharpness(reduced, left, top, block);
                if (score > bestScore) {
                    bestScore = score;
                    bestX = left;
                    bestY = top;
                }
            }
        }
        int left = clamp(Math.round(bestX * scale), 0, fullWidth - side);
        int top = clamp(Math.round(bestY * scale), 0, fullHeight - side);
        return new int[] {left, top, side, side};
    }

    /** {@link #sharpness} over one block of a copy. */
    private static double blockSharpness(@NonNull Luma luma, int left, int top, int side) {
        long sum = 0;
        int right = Math.min(luma.width - 1, left + side);
        int bottom = Math.min(luma.height - 1, top + side);
        for (int y = Math.max(0, top); y < bottom; y++) {
            for (int x = Math.max(0, left); x < right; x++) {
                int here = luma.at(x, y);
                int across = luma.at(x + 1, y) - here;
                int down = luma.at(x, y + 1) - here;
                sum += across * across + down * down;
            }
        }
        return sum;
    }

    /**
     * How much a frame's pixel counts towards the average, by how far its 3x3 sum of brightness
     * is from the reference's, nine times {@link #weight}'s difference in means. Looked up, since
     * it is asked of every pixel of every frame.
     */
    private static final int[] WEIGHT_BY_SUM_DIFFERENCE = new int[9 * 255 + 1];

    static {
        for (int difference = 0; difference < WEIGHT_BY_SUM_DIFFERENCE.length; difference++) {
            WEIGHT_BY_SUM_DIFFERENCE[difference] = weight(0, Math.round(difference / 9f));
        }
    }

    /**
     * The sum of the brightness over the 3x3 square around each pixel of a strip, which is what
     * frames are compared on: nine times the local mean, in which the sensor's grain averages out
     * while a moved edge does not. The strip's edge pixels repeat outwards.
     */
    @NonNull
    static int[] localSums(@NonNull int[] argb, int width, int height) {
        int count = width * height;
        int[] luma = new int[count];
        for (int i = 0; i < count; i++) {
            luma[i] = luma(argb[i]);
        }
        int[] across = new int[count];
        for (int y = 0; y < height; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                across[row + x] = luma[row + Math.max(0, x - 1)] + luma[row + x]
                        + luma[row + Math.min(width - 1, x + 1)];
            }
        }
        int[] sums = new int[count];
        for (int y = 0; y < height; y++) {
            int above = Math.max(0, y - 1) * width;
            int row = y * width;
            int below = Math.min(height - 1, y + 1) * width;
            for (int x = 0; x < width; x++) {
                sums[row + x] = across[above + x] + across[row + x] + across[below + x];
            }
        }
        return sums;
    }

    /**
     * How much a frame's pixel counts towards the average, from how far its local mean is from
     * the reference's: in full up to {@link #AGREE}, not at all from {@link #DISAGREE}, and in
     * between, less the further it is.
     */
    static int weight(int referenceMean, int frameMean) {
        int difference = Math.abs(referenceMean - frameMean);
        if (difference <= AGREE) {
            return FULL_WEIGHT;
        }
        if (difference >= DISAGREE) {
            return 0;
        }
        return FULL_WEIGHT * (DISAGREE - difference) / (DISAGREE - AGREE);
    }

    /** Running sums for one strip of the average, which starts as the reference alone. */
    static final class Accumulator {
        /** The strip's width in pixels. */
        final int width;
        /** The strip's height in pixels. */
        final int height;
        /** The reference's 3x3 sums of brightness, which every frame is compared with. */
        private final int[] mReferenceSums;
        /** The weighted sums of red. */
        private final int[] mRed;
        /** The weighted sums of green. */
        private final int[] mGreen;
        /** The weighted sums of blue. */
        private final int[] mBlue;
        /** The sums of the weights. */
        private final int[] mWeights;
        /** The reference's own pixels, whose alpha the average keeps. */
        private final int[] mReference;

        Accumulator(@NonNull int[] reference, int width, int height) {
            this.width = width;
            this.height = height;
            int count = width * height;
            mReference = reference;
            mReferenceSums = localSums(reference, width, height);
            mRed = new int[count];
            mGreen = new int[count];
            mBlue = new int[count];
            mWeights = new int[count];
            for (int i = 0; i < count; i++) {
                int pixel = reference[i];
                mRed[i] = FULL_WEIGHT * ((pixel >> 16) & 0xFF);
                mGreen[i] = FULL_WEIGHT * ((pixel >> 8) & 0xFF);
                mBlue[i] = FULL_WEIGHT * (pixel & 0xFF);
                mWeights[i] = FULL_WEIGHT;
            }
        }

        /**
         * Adds a frame already lined up with the reference.
         *
         * @param frame its pixels, which this may change where they are not valid
         * @param valid which of its pixels hold a value, or null for all: a frame that moved
         *     has nothing to give along the edge it moved away from. Those take the reference's
         *     pixels, so the squares compared beside them are whole, and are left out.
         */
        void add(@NonNull int[] frame, @Nullable boolean[] valid) {
            if (valid != null) {
                for (int i = 0; i < frame.length; i++) {
                    if (!valid[i]) {
                        frame[i] = mReference[i];
                    }
                }
            }
            int[] sums = localSums(frame, width, height);
            int[] reference = mReferenceSums;
            for (int i = 0; i < mWeights.length; i++) {
                if (valid != null && !valid[i]) {
                    continue;
                }
                int weight = WEIGHT_BY_SUM_DIFFERENCE[Math.abs(reference[i] - sums[i])];
                if (weight == 0) {
                    continue;
                }
                int pixel = frame[i];
                mRed[i] += weight * ((pixel >> 16) & 0xFF);
                mGreen[i] += weight * ((pixel >> 8) & 0xFF);
                mBlue[i] += weight * (pixel & 0xFF);
                mWeights[i] += weight;
            }
        }

        /** The average so far, as packed ARGB pixels. */
        @NonNull
        int[] average() {
            int[] out = new int[mWeights.length];
            for (int i = 0; i < out.length; i++) {
                int weight = mWeights[i];
                int half = weight / 2;
                int r = (mRed[i] + half) / weight;
                int g = (mGreen[i] + half) / weight;
                int b = (mBlue[i] + half) / weight;
                out[i] = (mReference[i] & 0xFF000000) | (r << 16) | (g << 8) | b;
            }
            return out;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
