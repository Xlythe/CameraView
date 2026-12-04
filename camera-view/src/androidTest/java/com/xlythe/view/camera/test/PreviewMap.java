package com.xlythe.view.camera.test;

import android.graphics.Bitmap;
import android.graphics.Color;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import java.util.Locale;

/**
 * How the preview shows a camera's frame, found by matching a screenshot of the preview against
 * the frame itself: which of the eight turns and flips it is shown by, and which middle part of
 * it fills the view.
 *
 * <p>Every way of showing the frame is tried, each turn and flip with every share of the frame's
 * width and height from 30% to all of it, and the one whose pixels best match the screenshot's is
 * taken. Nothing is assumed from the library, so a point of the frame can then be placed on the
 * view as a person sees it.</p>
 */
@RequiresApi(21)
final class PreviewMap {
    /** The turns and flips the frame can be shown by, in the order they are numbered. */
    static final String[] WAYS = {"as it is", "turned 90", "turned 180", "turned 270",
            "flipped left to right", "flipped top to bottom", "transposed", "anti-transposed"};

    /** The least share of the frame, across or down, tried as filling the view. */
    private static final double LEAST_SHARE = 0.3;

    /** The step between shares tried. */
    private static final double SHARE_STEP = 0.025;

    /** How many points across the view are compared. */
    private static final int COLUMNS = 48;

    /**
     * The part of the view compared, as fractions from its top and to its bottom: below the
     * status and action bars, which the test activity draws over the top of the preview, and
     * above the navigation handle.
     */
    private static final double TOP = 0.2;

    /** The bottom of the part of the view compared. See {@link #TOP}. */
    private static final double BOTTOM = 0.92;

    /** Which of {@link #WAYS} the frame is shown by. */
    final int way;

    /** The share of the frame's width, as shown, that fills the view's width. */
    final double across;

    /** The share of the frame's height, as shown, that fills the view's height. */
    final double down;

    /** How well the screenshot matches the frame shown so, from -1 to 1. */
    final double match;

    /** The best match of any other turn or flip, to say how sure {@link #way} is. */
    final double nextBest;

    private PreviewMap(int way, double across, double down, double match, double nextBest) {
        this.way = way;
        this.across = across;
        this.down = down;
        this.match = match;
        this.nextBest = nextBest;
    }

    /** Finds how a screenshot of the preview shows this frame. */
    @NonNull
    static PreviewMap find(@NonNull Bitmap shown, @NonNull SensorFrame frame) {
        int rows = Math.max(1, COLUMNS * shown.getHeight() / shown.getWidth());
        Bitmap small = Bitmap.createScaledBitmap(shown, COLUMNS, rows, true);
        double[] screen = new double[COLUMNS * rows];
        for (int y = 0; y < rows; y++) {
            for (int x = 0; x < COLUMNS; x++) {
                int pixel = small.getPixel(x, y);
                screen[y * COLUMNS + x] = 0.299 * Color.red(pixel) + 0.587 * Color.green(pixel)
                        + 0.114 * Color.blue(pixel);
            }
        }
        small.recycle();
        int first = (int) Math.ceil(TOP * rows);
        int last = (int) Math.floor(BOTTOM * rows);
        double[] compared = new double[(last - first) * COLUMNS];
        System.arraycopy(screen, first * COLUMNS, compared, 0, compared.length);
        int steps = (int) Math.round((1 - LEAST_SHARE) / SHARE_STEP) + 1;
        double[] best = new double[WAYS.length];
        double[][] bestShares = new double[WAYS.length][2];
        double[] sampled = new double[compared.length];
        double[] point = new double[2];
        for (int way = 0; way < WAYS.length; way++) {
            best[way] = -2;
            for (int i = 0; i < steps; i++) {
                double across = LEAST_SHARE + i * SHARE_STEP;
                for (int j = 0; j < steps; j++) {
                    double down = LEAST_SHARE + j * SHARE_STEP;
                    for (int y = first; y < last; y++) {
                        double v = (y + 0.5) / rows;
                        for (int x = 0; x < COLUMNS; x++) {
                            double u = (x + 0.5) / COLUMNS;
                            toFrame(way, 0.5 + (u - 0.5) * across, 0.5 + (v - 0.5) * down,
                                    point);
                            sampled[(y - first) * COLUMNS + x] = frame.at(point[0], point[1]);
                        }
                    }
                    double match = correlation(compared, sampled);
                    if (match > best[way]) {
                        best[way] = match;
                        bestShares[way][0] = across;
                        bestShares[way][1] = down;
                    }
                }
            }
        }
        int way = 0;
        for (int candidate = 1; candidate < WAYS.length; candidate++) {
            if (best[candidate] > best[way]) {
                way = candidate;
            }
        }
        double nextBest = -2;
        for (int candidate = 0; candidate < WAYS.length; candidate++) {
            if (candidate != way) {
                nextBest = Math.max(nextBest, best[candidate]);
            }
        }
        return new PreviewMap(way, bestShares[way][0], bestShares[way][1], best[way], nextBest);
    }

    /**
     * Where a point of the frame, as fractions across and down it, is on the view, as fractions
     * of the view across and down. Outside 0 to 1 is off the view.
     */
    @NonNull
    double[] toView(double x, double y) {
        double[] shown = fromFrame(way, x, y);
        return new double[] {0.5 + (shown[0] - 0.5) / across, 0.5 + (shown[1] - 0.5) / down};
    }

    @NonNull
    @Override
    public String toString() {
        return String.format(Locale.US, "the frame %s, %.0f%% of it across and %.0f%% down"
                        + " filling the view (match %.2f, next best turn or flip %.2f)",
                WAYS[way], across * 100, down * 100, match, nextBest);
    }

    /**
     * Where a point of the frame as shown, as fractions, is in the frame itself, written into
     * {@code out} rather than a new array, since it is asked millions of times.
     */
    private static void toFrame(int way, double p, double q, @NonNull double[] out) {
        switch (way) {
            case 1: out[0] = q; out[1] = 1 - p; break;
            case 2: out[0] = 1 - p; out[1] = 1 - q; break;
            case 3: out[0] = 1 - q; out[1] = p; break;
            case 4: out[0] = 1 - p; out[1] = q; break;
            case 5: out[0] = p; out[1] = 1 - q; break;
            case 6: out[0] = q; out[1] = p; break;
            case 7: out[0] = 1 - q; out[1] = 1 - p; break;
            default: out[0] = p; out[1] = q; break;
        }
    }

    /** The inverse of {@link #toFrame}: where a point of the frame is in the frame as shown. */
    @NonNull
    private static double[] fromFrame(int way, double x, double y) {
        switch (way) {
            case 1: return new double[] {1 - y, x};
            case 3: return new double[] {y, 1 - x};
            default:
                double[] shown = new double[2];
                toFrame(way, x, y, shown);
                return shown;
        }
    }

    private static double correlation(@NonNull double[] a, @NonNull double[] b) {
        double meanA = 0;
        double meanB = 0;
        for (int i = 0; i < a.length; i++) {
            meanA += a[i] / a.length;
            meanB += b[i] / b.length;
        }
        double covariance = 0;
        double varianceA = 0;
        double varianceB = 0;
        for (int i = 0; i < a.length; i++) {
            covariance += (a[i] - meanA) * (b[i] - meanB);
            varianceA += (a[i] - meanA) * (a[i] - meanA);
            varianceB += (b[i] - meanB) * (b[i] - meanB);
        }
        return varianceA == 0 || varianceB == 0 ? 0
                : covariance / Math.sqrt(varianceA * varianceB);
    }
}
