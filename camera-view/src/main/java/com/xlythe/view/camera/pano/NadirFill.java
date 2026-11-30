package com.xlythe.view.camera.pano;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import java.util.List;

/**
 * Fills the hole a sweep leaves under the camera, where the tripod, the hand or the feet were and
 * no frame looked, with the floor around it carried in smoothly.
 *
 * <p>The cap round the nadir is unrolled into a disc centred on it, an azimuthal equidistant
 * picture where a pixel covers the same angle everywhere, so the fill spreads evenly in every
 * direction instead of along the equirectangular picture's rows, which near a pole all meet in
 * one point. What the frames saw is put into the disc, and the hole is filled from it by a
 * push-pull pyramid (Gortler et al., 1996): each coarser level averages what is known below it,
 * and each finer one takes from the coarser what it lacks. The hole comes out as the colours round
 * its edge blended towards its middle, which is what a viewer expects to see under the camera and
 * what the photo sphere metadata then marks as outside the largest valid rectangle.</p>
 */
@WorkerThread
final class NadirFill {
    /** Only a hole entirely below this pitch is filled; a larger one is a sweep left short. */
    static final double LOWEST_PITCH = -40;

    /** How far round the hole the disc reaches, in degrees, to have a ring of floor to fill from. */
    static final double RIM_DEGREES = 8;

    /** The filled picture: the disc, its centre the nadir, at the small picture's scale. */
    private final ArgbImage mDisc;

    /** The disc's angle from the nadir to its edge, in degrees. */
    private final double mRadiusDegrees;

    /** The pitch above which nothing is filled. */
    final double holeTop;

    private NadirFill(ArgbImage disc, double radiusDegrees, double holeTop) {
        mDisc = disc;
        mRadiusDegrees = radiusDegrees;
        this.holeTop = holeTop;
    }

    /**
     * The fill for the hole round the nadir, or null when there is none to fill, or the hole
     * reaches too high to be the floor under the camera.
     *
     * @param labels which frame owns each pixel of the small picture, rows from {@code top}
     */
    @Nullable
    static NadirFill of(@NonNull int[] labels, int top, int rows, @NonNull Equirect small,
            @NonNull List<FrameWarp> warps, @NonNull StitchFrame[] frames) {
        int topRow = holeTopRow(labels, top, rows, small.width, small.height);
        if (topRow < 0) {
            return null;
        }
        double holeTop = Math.toDegrees(small.pitch(topRow));
        if (holeTop > LOWEST_PITCH) {
            return null;
        }
        FrameWarp[] byFrame = new FrameWarp[frames.length];
        for (FrameWarp warp : warps) {
            byFrame[warp.frame] = warp;
        }
        double radius = 90 + holeTop + RIM_DEGREES;
        double pixelsPerDegree = small.width / 360.0;
        int side = 2 * (int) Math.ceil(radius * pixelsPerDegree) + 1;
        float[][] planes = new float[3][side * side];
        float[] weight = new float[side * side];
        double half = (side - 1) / 2.0;
        for (int v = 0; v < side; v++) {
            for (int u = 0; u < side; u++) {
                // Up the disc is north and right is east, as seen looking down.
                double dx = (u - half) / half;
                double dy = (v - half) / half;
                double rho = Math.hypot(dx, dy) * radius;
                if (rho > radius) {
                    continue;
                }
                double azimuth = Math.toDegrees(Math.atan2(dx, -dy));
                int x = small.wrap((int) Math.floor(small.xOf(azimuth, 0) + 0.5));
                int y = (int) Math.floor(small.yOf(rho - 90) + 0.5);
                int row = y - top;
                if (row < 0 || row >= rows) {
                    continue;
                }
                int label = labels[row * small.width + x];
                if (label == SeamFinder.NONE || byFrame[label] == null) {
                    continue;
                }
                int argb = byFrame[label].at(x, y, small.width);
                if (argb == 0) {
                    continue;
                }
                int p = v * side + u;
                float[] gains = frames[label].gains;
                planes[0][p] = ArgbImage.red(argb) * gains[0];
                planes[1][p] = ArgbImage.green(argb) * gains[1];
                planes[2][p] = ArgbImage.blue(argb) * gains[2];
                weight[p] = 1;
            }
        }
        pushPull(planes, weight, side);
        int[] pixels = new int[side * side];
        for (int p = 0; p < pixels.length; p++) {
            pixels[p] = 0xFF000000 | (clamp(planes[0][p]) << 16) | (clamp(planes[1][p]) << 8)
                    | clamp(planes[2][p]);
        }
        return new NadirFill(new ArgbImage(pixels, side, side), radius, holeTop);
    }

    /**
     * The highest row the hole round the nadir reaches: the empty pixels joined to the bottom
     * row, followed up through empty neighbours and round the picture's seam. A gap elsewhere,
     * a sliver two frames left between them at the horizon, is not part of it, and does not
     * stop the floor being filled.
     *
     * @param labels which frame owns each pixel of the small picture, rows from {@code top}
     * @return the row, counted from the small picture's top, or -1 where the bottom row is
     *     covered and there is no hole
     */
    static int holeTopRow(@NonNull int[] labels, int top, int rows, int width, int height) {
        boolean[] seen = new boolean[width * height];
        int[] queue = new int[width * height];
        int head = 0;
        int tail = 0;
        for (int x = 0; x < width; x++) {
            int p = (height - 1) * width + x;
            if (isEmpty(labels, top, rows, width, x, height - 1)) {
                seen[p] = true;
                queue[tail++] = p;
            }
        }
        if (tail == 0) {
            return -1;
        }
        int highest = height - 1;
        while (head < tail) {
            int p = queue[head++];
            int x = p % width;
            int y = p / width;
            highest = Math.min(highest, y);
            int[][] next = {{(x + 1) % width, y}, {(x + width - 1) % width, y}, {x, y - 1},
                    {x, y + 1}};
            for (int[] n : next) {
                if (n[1] < height / 2 || n[1] >= height) {
                    continue;
                }
                int q = n[1] * width + n[0];
                if (!seen[q] && isEmpty(labels, top, rows, width, n[0], n[1])) {
                    seen[q] = true;
                    queue[tail++] = q;
                }
            }
        }
        return highest;
    }

    /** Whether no frame owns a pixel of the small picture. */
    private static boolean isEmpty(@NonNull int[] labels, int top, int rows, int width, int x,
            int y) {
        int row = y - top;
        return row < 0 || row >= rows || labels[row * width + x] == SeamFinder.NONE;
    }

    /** Whether the fill reaches a world direction, given as its upward component. */
    boolean covers(double up) {
        return up < Math.sin(Math.toRadians(mRadiusDegrees - 90));
    }

    /** The fill's colour in a world direction it {@link #covers}. */
    int colour(double east, double north, double up) {
        double pitch = Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, up))));
        double rho = (pitch + 90) / mRadiusDegrees;
        double azimuth = Math.atan2(east, north);
        double half = (mDisc.width - 1) / 2.0;
        float u = (float) (half + Math.sin(azimuth) * rho * half);
        float v = (float) (half - Math.cos(azimuth) * rho * half);
        u = Math.max(0, Math.min(mDisc.width - 1.001f, u));
        v = Math.max(0, Math.min(mDisc.height - 1.001f, v));
        return mDisc.sample(u, v);
    }

    /**
     * Fills every pixel without weight from the pixels round it: averages down a pyramid of what
     * is known, then takes back up into each pixel the coarser level's colour in the measure it
     * lacks its own.
     */
    static void pushPull(@NonNull float[][] planes, @NonNull float[] weight, int side) {
        if (side <= 1) {
            return;
        }
        int half = (side + 1) / 2;
        float[][] coarse = new float[planes.length][half * half];
        float[] coarseWeight = new float[half * half];
        for (int y = 0; y < side; y++) {
            for (int x = 0; x < side; x++) {
                int p = y * side + x;
                int q = (y / 2) * half + x / 2;
                float w = weight[p];
                coarseWeight[q] += w;
                for (int c = 0; c < planes.length; c++) {
                    coarse[c][q] += planes[c][p] * w;
                }
            }
        }
        for (int q = 0; q < coarseWeight.length; q++) {
            if (coarseWeight[q] > 0) {
                for (int c = 0; c < planes.length; c++) {
                    coarse[c][q] /= coarseWeight[q];
                }
                coarseWeight[q] = Math.min(1, coarseWeight[q]);
            }
        }
        if (half < side) {
            pushPull(coarse, coarseWeight, half);
        }
        for (int y = 0; y < side; y++) {
            for (int x = 0; x < side; x++) {
                int p = y * side + x;
                float w = Math.min(1, weight[p]);
                if (w >= 1) {
                    continue;
                }
                // The coarser level, read between its pixels so the fill has no blocks.
                float[] fill = bilinear(coarse, half, (x - 0.5f) / 2f, (y - 0.5f) / 2f);
                for (int c = 0; c < planes.length; c++) {
                    planes[c][p] = w * planes[c][p] + (1 - w) * fill[c];
                }
                weight[p] = 1;
            }
        }
    }

    @NonNull
    private static float[] bilinear(@NonNull float[][] planes, int side, float x, float y) {
        x = Math.max(0, Math.min(side - 1, x));
        y = Math.max(0, Math.min(side - 1, y));
        int x0 = (int) x;
        int y0 = (int) y;
        int x1 = Math.min(side - 1, x0 + 1);
        int y1 = Math.min(side - 1, y0 + 1);
        float fx = x - x0;
        float fy = y - y0;
        float[] out = new float[planes.length];
        for (int c = 0; c < planes.length; c++) {
            float[] p = planes[c];
            float topValue = p[y0 * side + x0] + fx * (p[y0 * side + x1] - p[y0 * side + x0]);
            float bottom = p[y1 * side + x0] + fx * (p[y1 * side + x1] - p[y1 * side + x0]);
            out[c] = topValue + fy * (bottom - topValue);
        }
        return out;
    }

    private static int clamp(float value) {
        return Math.max(0, Math.min(255, Math.round(value)));
    }
}
