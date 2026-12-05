package com.xlythe.view.camera.edit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * How a recording's picture moves from one frame to the next, measured from the frames alone,
 * for steadying a recording that has no motion track: a shift, a roll and a change of scale,
 * fitted to the picture as a whole.
 *
 * <p>Each frame's brightness is compared block by block with the frame before, at two sizes. At
 * half size, each block is searched for over a wide reach, which a fast pan needs; a similarity
 * fitted to those blocks then says where to look at full size, where each block is searched for
 * again nearby and to a fraction of a pixel. A block is matched by normalised cross-correlation,
 * so a change of exposure does not move it, and a block with too little detail or no clear match
 * is left out.</p>
 *
 * <p>The fit starts from the median of the blocks' shifts, then keeps only the blocks that agree
 * with it and fits again. So a subject crossing the frame, which moves some blocks its own way,
 * does not move the camera, as long as it covers less than about half of them.</p>
 *
 * <p>Pictures are brightness, row by row, with x to the right and y down. Shifts are measured at
 * the middle of the picture, and a roll is positive from x towards y, which looks clockwise.</p>
 */
final class FrameShake {
    /** The longer side, in samples, that each frame is shrunk to before it is compared. */
    static final int WORKING_SIZE = 320;

    /** The side of a block at half size, in samples. */
    private static final int COARSE_BLOCK = 16;

    /** How far a block is searched for at half size, in samples either way. */
    private static final int COARSE_REACH = 12;

    /** The side of a block at full size, in samples. */
    private static final int FINE_BLOCK = 24;

    /** How far a block is searched for at full size, around where the half-size fit puts it. */
    private static final int FINE_REACH = 3;

    /**
     * The least standard deviation of a block's brightness, out of 255, for it to be matched: a
     * flat wall or sky matches anywhere.
     */
    private static final double MIN_DETAIL = 3;

    /** The weakest correlation that counts as a block's match. */
    private static final double MIN_MATCH = 0.6;

    /** How far, in samples, a block may be from the fit and still count as agreeing with it. */
    private static final double AGREEMENT = 1;

    /** The fewest agreeing blocks a fit is trusted on. */
    @VisibleForTesting
    static final int MIN_BLOCKS = 6;

    /** How many times the blocks that agree are fitted again. */
    private static final int FITS = 3;

    private FrameShake() {}

    /**
     * How the picture moved from one frame to the next: {shift x, shift y, roll in radians,
     * scale}, in the frames' samples, or null where too little of it could be matched, as across
     * a cut, or in the dark.
     *
     * @param previous the earlier frame's brightness, width by height
     * @param current the later frame's brightness, the same size
     */
    @Nullable
    static double[] measure(@NonNull float[] previous, @NonNull float[] current, int width,
            int height) {
        int coarseWidth = width / 2;
        int coarseHeight = height / 2;
        float[] coarsePrevious = half(previous, width, height);
        float[] coarseCurrent = half(current, width, height);
        List<double[]> coarse = match(coarsePrevious, coarseCurrent, coarseWidth, coarseHeight,
                COARSE_BLOCK, COARSE_REACH, null);
        double[] guess = fit(coarse, coarseWidth, coarseHeight);
        if (guess == null) {
            return null;
        }
        // The half-size fit, at full size: the same roll and scale, twice the shift.
        double[] scaled = {guess[0] * 2, guess[1] * 2, guess[2], guess[3]};
        double[] fine = fit(match(previous, current, width, height, FINE_BLOCK, FINE_REACH,
                scaled), width, height);
        return fine != null ? fine : scaled;
    }

    /**
     * A picture's brightness averaged down so its longer side is {@link #WORKING_SIZE}, or kept
     * as it is where it is no larger.
     *
     * @param luma the brightness of each pixel, row by row, at a row stride
     * @param size where the shrunk picture's width and height are written
     */
    @NonNull
    static float[] shrink(@NonNull byte[] luma, int width, int height, int rowStride,
            @NonNull int[] size) {
        double factor = Math.max(1, Math.max(width, height) / (double) WORKING_SIZE);
        int shrunkWidth = (int) Math.round(width / factor);
        int shrunkHeight = (int) Math.round(height / factor);
        float[] shrunk = new float[shrunkWidth * shrunkHeight];
        int[] counts = new int[shrunk.length];
        for (int y = 0; y < height; y++) {
            int row = Math.min(shrunkHeight - 1, (int) (y / factor)) * shrunkWidth;
            for (int x = 0; x < width; x++) {
                int at = row + Math.min(shrunkWidth - 1, (int) (x / factor));
                shrunk[at] += luma[y * rowStride + x] & 0xFF;
                counts[at]++;
            }
        }
        for (int i = 0; i < shrunk.length; i++) {
            if (counts[i] > 0) {
                shrunk[i] /= counts[i];
            }
        }
        size[0] = shrunkWidth;
        size[1] = shrunkHeight;
        return shrunk;
    }

    /** A picture averaged down to half its size, two by two. */
    @NonNull
    private static float[] half(@NonNull float[] picture, int width, int height) {
        int halfWidth = width / 2;
        int halfHeight = height / 2;
        float[] half = new float[halfWidth * halfHeight];
        for (int y = 0; y < halfHeight; y++) {
            for (int x = 0; x < halfWidth; x++) {
                int at = 2 * y * width + 2 * x;
                half[y * halfWidth + x] = (picture[at] + picture[at + 1] + picture[at + width]
                        + picture[at + width + 1]) / 4;
            }
        }
        return half;
    }

    /**
     * Each block of the earlier picture with enough detail, found again in the later one:
     * {block centre x, centre y, shift x, shift y, correlation}, with the centre measured from
     * the middle of the picture.
     *
     * @param guess where to look, as a similarity {shift x, shift y, roll, scale}, or null to
     *     look around each block's own place
     */
    @NonNull
    private static List<double[]> match(@NonNull float[] previous, @NonNull float[] current,
            int width, int height, int block, int reach, @Nullable double[] guess) {
        List<double[]> found = new ArrayList<>();
        double middleX = width / 2.0;
        double middleY = height / 2.0;
        // Blocks side by side, a reach in from the edges at half size, so most of each search
        // lands within the later picture.
        int inset = guess == null ? reach : 1;
        for (int top = inset; top + block + inset <= height; top += block) {
            for (int left = inset; left + block + inset <= width; left += block) {
                double[] stats = stats(previous, width, left, top, block);
                if (stats[1] < MIN_DETAIL) {
                    continue;
                }
                double centreX = left + block / 2.0 - middleX;
                double centreY = top + block / 2.0 - middleY;
                int aroundX = 0;
                int aroundY = 0;
                if (guess != null) {
                    double[] moved = apply(guess, centreX, centreY);
                    aroundX = (int) Math.round(moved[0] - centreX);
                    aroundY = (int) Math.round(moved[1] - centreY);
                }
                double[] shift = search(previous, current, width, height, left, top, block,
                        stats, aroundX, aroundY, reach);
                if (shift != null) {
                    found.add(new double[] {centreX, centreY, shift[0], shift[1], shift[2]});
                }
            }
        }
        return found;
    }

    /** A block's mean brightness and standard deviation. */
    @NonNull
    private static double[] stats(@NonNull float[] picture, int width, int left, int top,
            int block) {
        double sum = 0;
        double squares = 0;
        for (int y = top; y < top + block; y++) {
            for (int x = left; x < left + block; x++) {
                double value = picture[y * width + x];
                sum += value;
                squares += value * value;
            }
        }
        int n = block * block;
        double mean = sum / n;
        return new double[] {mean, Math.sqrt(Math.max(0, squares / n - mean * mean))};
    }

    /**
     * Where a block of the earlier picture shows in the later one, within a reach of a shift:
     * {shift x, shift y, correlation}, to a fraction of a sample, or null where its best match
     * is weak, at the edge of the search, or off the picture.
     */
    @Nullable
    private static double[] search(@NonNull float[] previous, @NonNull float[] current,
            int width, int height, int left, int top, int block, @NonNull double[] stats,
            int aroundX, int aroundY, int reach) {
        int side = 2 * reach + 1;
        double[] scores = new double[side * side];
        Arrays.fill(scores, Double.NaN);
        int best = -1;
        for (int dy = -reach; dy <= reach; dy++) {
            for (int dx = -reach; dx <= reach; dx++) {
                int x = left + aroundX + dx;
                int y = top + aroundY + dy;
                if (x < 0 || y < 0 || x + block > width || y + block > height) {
                    continue;
                }
                int at = (dy + reach) * side + dx + reach;
                scores[at] = correlation(previous, current, width, left, top, x, y, block,
                        stats);
                if (best < 0 || scores[at] > scores[best]) {
                    best = at;
                }
            }
        }
        if (best < 0 || scores[best] < MIN_MATCH) {
            return null;
        }
        int bestX = best % side;
        int bestY = best / side;
        if (bestX == 0 || bestY == 0 || bestX == side - 1 || bestY == side - 1) {
            // Still rising at the edge of the search: the block moved further than it reaches.
            return null;
        }
        double subX = vertex(scores[best - 1], scores[best], scores[best + 1]);
        double subY = vertex(scores[best - side], scores[best], scores[best + side]);
        if (Double.isNaN(subX) || Double.isNaN(subY)) {
            return null;
        }
        return new double[] {aroundX + bestX - reach + subX, aroundY + bestY - reach + subY,
                scores[best]};
    }

    /** The normalised cross-correlation of a block of one picture with one of another. */
    private static double correlation(@NonNull float[] previous, @NonNull float[] current,
            int width, int left, int top, int x, int y, int block, @NonNull double[] stats) {
        double sum = 0;
        double squares = 0;
        double products = 0;
        for (int row = 0; row < block; row++) {
            int from = (top + row) * width + left;
            int to = (y + row) * width + x;
            for (int column = 0; column < block; column++) {
                double value = current[to + column];
                sum += value;
                squares += value * value;
                products += value * previous[from + column];
            }
        }
        int n = block * block;
        double mean = sum / n;
        double deviation = Math.sqrt(Math.max(0, squares / n - mean * mean));
        if (deviation < 1e-6) {
            return 0;
        }
        return (products / n - mean * stats[0]) / (deviation * stats[1]);
    }

    /**
     * Where between samples the peak of three scores is, from -0.5 to 0.5: the vertex of the
     * parabola through them. NaN where one is missing.
     */
    private static double vertex(double before, double at, double after) {
        double denominator = before - 2 * at + after;
        if (Double.isNaN(denominator)) {
            return Double.NaN;
        }
        return denominator >= 0 ? 0
                : Math.max(-0.5, Math.min(0.5, 0.5 * (before - after) / denominator));
    }

    /**
     * The similarity {shift x, shift y, roll, scale} that best explains the blocks' shifts, fitted
     * to those that agree with it, or null where too few do.
     */
    @VisibleForTesting
    @Nullable
    static double[] fit(@NonNull List<double[]> blocks, int width, int height) {
        if (blocks.size() < MIN_BLOCKS) {
            return null;
        }
        // The median shift first: a crossing subject cannot pull it as it would a mean.
        double[] xs = new double[blocks.size()];
        double[] ys = new double[blocks.size()];
        for (int i = 0; i < xs.length; i++) {
            xs[i] = blocks.get(i)[2];
            ys[i] = blocks.get(i)[3];
        }
        double[] similarity = {median(xs), median(ys), 0, 1};
        // A roll moves the corners furthest, so the first round allows for a small one there.
        double reach = 0.01 * Math.hypot(width, height) / 2;
        for (int round = 0; round < FITS; round++) {
            double allowed = AGREEMENT + (round == 0 ? reach : 0);
            List<double[]> agreeing = new ArrayList<>();
            for (double[] b : blocks) {
                double[] moved = apply(similarity, b[0], b[1]);
                if (Math.hypot(b[0] + b[2] - moved[0], b[1] + b[3] - moved[1]) <= allowed) {
                    agreeing.add(b);
                }
            }
            if (agreeing.size() < MIN_BLOCKS) {
                return null;
            }
            double[] fitted = leastSquares(agreeing);
            if (fitted == null) {
                return null;
            }
            similarity = fitted;
        }
        return similarity;
    }

    /**
     * The similarity that best fits blocks' shifts, weighted by how well each matched: with a
     * point (x, y) moving by (a x - b y + tx, b x + a y + ty), solved for a, b, tx and ty.
     */
    @Nullable
    private static double[] leastSquares(@NonNull List<double[]> blocks) {
        // The normal equations, with the unknowns in the order a, b, tx, ty.
        double[][] m = new double[4][5];
        for (double[] block : blocks) {
            double x = block[0];
            double y = block[1];
            double w = block[4];
            double[][] rows = {{x, -y, 1, 0, block[2]}, {y, x, 0, 1, block[3]}};
            for (double[] row : rows) {
                for (int i = 0; i < 4; i++) {
                    for (int j = 0; j < 5; j++) {
                        m[i][j] += w * row[i] * row[j];
                    }
                }
            }
        }
        double[] solved = solve(m);
        if (solved == null) {
            return null;
        }
        double scaleCos = 1 + solved[0];
        double scaleSin = solved[1];
        return new double[] {solved[2], solved[3], Math.atan2(scaleSin, scaleCos),
                Math.hypot(scaleCos, scaleSin)};
    }

    /** Solves a 4 by 4 system given as rows of its matrix with the right-hand side last. */
    @Nullable
    private static double[] solve(@NonNull double[][] m) {
        int n = 4;
        for (int column = 0; column < n; column++) {
            int pivot = column;
            for (int row = column + 1; row < n; row++) {
                if (Math.abs(m[row][column]) > Math.abs(m[pivot][column])) {
                    pivot = row;
                }
            }
            if (Math.abs(m[pivot][column]) < 1e-9) {
                return null;
            }
            double[] swap = m[column];
            m[column] = m[pivot];
            m[pivot] = swap;
            for (int row = 0; row < n; row++) {
                if (row == column) {
                    continue;
                }
                double factor = m[row][column] / m[column][column];
                for (int j = column; j <= n; j++) {
                    m[row][j] -= factor * m[column][j];
                }
            }
        }
        double[] solved = new double[n];
        for (int i = 0; i < n; i++) {
            solved[i] = m[i][n] / m[i][i];
        }
        return solved;
    }

    /**
     * Where a similarity {shift x, shift y, roll, scale} takes a point, measured from the middle
     * of the picture.
     */
    @NonNull
    static double[] apply(@NonNull double[] similarity, double x, double y) {
        double cos = similarity[3] * Math.cos(similarity[2]);
        double sin = similarity[3] * Math.sin(similarity[2]);
        return new double[] {cos * x - sin * y + similarity[0], sin * x + cos * y + similarity[1]};
    }

    private static double median(@NonNull double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int middle = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[middle]
                : (sorted[middle - 1] + sorted[middle]) / 2;
    }
}
