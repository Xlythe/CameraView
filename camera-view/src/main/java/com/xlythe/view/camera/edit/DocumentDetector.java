package com.xlythe.view.camera.edit;

import android.graphics.Bitmap;
import android.graphics.Color;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds what a crop wants to snap to in a picture: the four corners of a page or card lying on
 * something of another shade, and the bars a screenshot has across its top and bottom.
 *
 * <p>It looks for a page in a copy no more than {@link #SIZE} pixels across, quickly enough to
 * run when a picture is shown. A page is found as the largest patch, lighter or darker than its
 * surroundings by Otsu's threshold, that the picture's middle falls in and that does not fill
 * the picture; its corners are the four points of its outline that enclose the most area. A bar
 * is a band from the picture's edge whose rows are mostly one colour, which ends sharply, read
 * at full size.</p>
 *
 * <p>The camera's framing analysis reads pages from its frames' brightness through
 * {@link #find(int[], int, int)}, shrunk to the same size.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class DocumentDetector {
    /** The longest side the picture is shrunk to, and the most a brightness image passed in has. */
    public static final int SIZE = 256;

    /** The least share of the picture a page takes. */
    private static final float MIN_PAGE_SHARE = 0.08f;

    /** The most share of the picture a page takes; more, and there is nothing to square up. */
    private static final float MAX_PAGE_SHARE = 0.97f;

    /** How much of what the four corners enclose the patch must fill, to be four-sided. */
    private static final float MIN_FILL = 0.85f;

    /**
     * The most of a patch's pixels that may lie on the picture's edge, as a share of the edge:
     * more, and it runs out of the picture, so it is the background, or a page cut off.
     */
    private static final float MAX_EDGE_SHARE = 0.01f;

    /** How far apart, in RGB, a bar's colour and what follows it must be. */
    private static final double BAR_CONTRAST = 60;

    /** The share of a bar's row that its colour must cover; icons and text take the rest. */
    private static final float BAR_SHARE = 0.6f;

    /** The share of the row after a bar its colour may still cover, for the bar to end. */
    private static final float BAR_END_SHARE = 0.2f;

    /** A bar's least and most height, as shares of the picture's. */
    private static final float MIN_BAR = 0.012f;
    private static final float MAX_BAR = 0.12f;

    private DocumentDetector() {}

    /**
     * The four corners of a page or card in a picture, as fractions of it, clockwise from the
     * top left, each x then y; or null if there is none to find.
     */
    @AnyThread
    @Nullable
    static float[] findCorners(@NonNull Bitmap picture) {
        Bitmap small = shrink(picture);
        int width = small.getWidth();
        int height = small.getHeight();
        int[] pixels = new int[width * height];
        small.getPixels(pixels, 0, width, 0, 0, width, height);
        if (small != picture) {
            small.recycle();
        }
        int[] luma = new int[pixels.length];
        for (int i = 0; i < pixels.length; i++) {
            int c = pixels[i];
            luma[i] = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000;
        }
        Page page = find(luma, width, height);
        return page == null ? null : page.corners;
    }

    /**
     * The page or card in a brightness image no more than {@link #SIZE} pixels across, or null
     * if there is none to find.
     *
     * @param luma each pixel's brightness, 0 to 255, row by row
     */
    @AnyThread
    @Nullable
    public static Page find(@NonNull int[] luma, int width, int height) {
        int threshold = otsu(luma);
        float[] best = null;
        int bestArea = 0;
        float bestFill = 0;
        boolean bestBright = false;
        for (int bright = 0; bright < 2; bright++) {
            boolean[] mask = new boolean[luma.length];
            for (int i = 0; i < luma.length; i++) {
                mask[i] = (luma[i] > threshold) == (bright == 1);
            }
            int[] patch = patchAtMiddle(mask, width, height);
            if (patch == null) {
                continue;
            }
            // Text leaves holes in a page's patch; the area within its outline is what counts.
            int area = spanArea(patch, width);
            if (area < MIN_PAGE_SHARE * luma.length || area > MAX_PAGE_SHARE * luma.length
                    || area <= bestArea || onEdge(patch, width, height)
                    > MAX_EDGE_SHARE * 2 * (width + height)) {
                continue;
            }
            float[] quad = corners(patch, width);
            if (quad == null || area < MIN_FILL * areaOf(quad)) {
                continue;
            }
            best = quad;
            bestArea = area;
            bestFill = (float) Math.min(1, area / areaOf(quad));
            bestBright = bright == 1;
        }
        if (best == null) {
            return null;
        }
        float[] fractions = toFractions(best, width, height);
        if (fractions == null) {
            return null;
        }
        return new Page(fractions, bestFill, contrast(luma, threshold, bestBright));
    }

    /**
     * How far apart the page's shade and its surroundings' are, from 0 to 1: the mean brightness
     * on the page's side of the threshold against the mean on the other.
     */
    private static float contrast(@NonNull int[] luma, int threshold, boolean brightPage) {
        long pageSum = 0;
        long restSum = 0;
        int pageCount = 0;
        int restCount = 0;
        for (int value : luma) {
            if ((value > threshold) == brightPage) {
                pageSum += value;
                pageCount++;
            } else {
                restSum += value;
                restCount++;
            }
        }
        if (pageCount == 0 || restCount == 0) {
            return 0f;
        }
        return Math.abs(pageSum / (float) pageCount - restSum / (float) restCount) / 255f;
    }

    /**
     * A page found in a brightness image, and how cleanly it stands out.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public static final class Page {
        /** Its corners as fractions of the image, clockwise from the top left, each x then y. */
        @NonNull
        public final float[] corners;

        /**
         * How much of what its corners enclose the page fills, from 0.85, the least a page
         * found has, to 1: a true four-sided page fills nearly all of it.
         */
        public final float fill;

        /** How far apart its shade and its surroundings' are, from 0 to 1. */
        public final float contrast;

        Page(@NonNull float[] corners, float fill, float contrast) {
            this.corners = corners;
            this.fill = fill;
            this.contrast = contrast;
        }
    }

    /**
     * Corners in pixels of the shrunk copy as fractions of it, or null if they make no
     * perspective. Kept apart from where the corners may be null: Android 4's verifier types a
     * value read from an array that may be null as an int, and refuses float arithmetic on it.
     */
    @Nullable
    private static float[] toFractions(@NonNull float[] quad, int width, int height) {
        float[] fractions = new float[8];
        for (int i = 0; i < 8; i += 2) {
            fractions[i] = clamp((quad[i] + 0.5f) / width);
            fractions[i + 1] = clamp((quad[i + 1] + 0.5f) / height);
        }
        return Perspective.isValid(fractions) ? fractions : null;
    }

    /**
     * Where a screenshot's bars end, as fractions of its height: {top, bottom}, where the top
     * bar ends and the bottom one begins, 0 and 1 where there is none; or null if it has
     * neither. Read at the picture's own size, since a bar's edge is one row.
     */
    @AnyThread
    @Nullable
    static float[] findBars(@NonNull Bitmap picture) {
        int height = picture.getHeight();
        int top = barEnd(picture, false);
        int bottom = barEnd(picture, true);
        if (top < 0 && bottom < 0) {
            return null;
        }
        return new float[] {
            top < 0 ? 0f : top / (float) height, bottom < 0 ? 1f : bottom / (float) height
        };
    }

    /**
     * Where a bar along the top, or the bottom, ends: the first row past it from the top, or the
     * first row of it from the bottom; or -1 if there is no bar.
     */
    private static int barEnd(@NonNull Bitmap picture, boolean fromBottom) {
        int width = picture.getWidth();
        int height = picture.getHeight();
        int[] row = new int[width];
        int first = fromBottom ? height - 1 : 0;
        int step = fromBottom ? -1 : 1;
        picture.getPixels(row, 0, width, 0, first, width, 1);
        int colour = dominant(row)[0];
        int rows = 0;
        int limit = (int) (MAX_BAR * height) + 1;
        for (int y = first; y >= 0 && y < height && rows <= limit; y += step) {
            picture.getPixels(row, 0, width, 0, y, width, 1);
            int[] found = dominant(row);
            if (found[0] != colour || found[1] < BAR_SHARE * width) {
                break;
            }
            rows++;
        }
        if (rows < MIN_BAR * height || rows > MAX_BAR * height) {
            return -1;
        }
        int after = first + rows * step;
        if (after < 0 || after >= height) {
            return -1;
        }
        int[] bar = new int[width];
        picture.getPixels(bar, 0, width, 0, first, width, 1);
        picture.getPixels(row, 0, width, 0, after, width, 1);
        // A bar ends sharply, in something of another colour, not as a gradient moves on.
        if (share(row, colour) > BAR_END_SHARE * width
                || distance(mean(bar), mean(row)) < BAR_CONTRAST) {
            return -1;
        }
        return fromBottom ? after + 1 : after;
    }

    /** A row's most common colour, to 4 bits a channel, and how many pixels have it. */
    @NonNull
    private static int[] dominant(@NonNull int[] row) {
        int[] counts = new int[4096];
        int best = 0;
        for (int color : row) {
            int bin = bin(color);
            if (++counts[bin] > counts[best]) {
                best = bin;
            }
        }
        return new int[] {best, counts[best]};
    }

    /** How many of a row's pixels have a colour, to 4 bits a channel. */
    private static int share(@NonNull int[] row, int colour) {
        int count = 0;
        for (int color : row) {
            if (bin(color) == colour) {
                count++;
            }
        }
        return count;
    }

    /** A row's mean colour, as {red, green, blue}. */
    @NonNull
    private static double[] mean(@NonNull int[] row) {
        double[] sum = new double[3];
        for (int color : row) {
            sum[0] += Color.red(color);
            sum[1] += Color.green(color);
            sum[2] += Color.blue(color);
        }
        for (int i = 0; i < 3; i++) {
            sum[i] /= row.length;
        }
        return sum;
    }

    private static double distance(@NonNull double[] a, @NonNull double[] b) {
        return Math.sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1])
                + (a[2] - b[2]) * (a[2] - b[2]));
    }

    private static int bin(int color) {
        return ((Color.red(color) >> 4) << 8) | ((Color.green(color) >> 4) << 4)
                | (Color.blue(color) >> 4);
    }

    /** The area within a patch's outline, row by row, so holes in it count. */
    private static int spanArea(@NonNull int[] patch, int width) {
        Map<Integer, int[]> spans = new HashMap<>();
        for (int at : patch) {
            int y = at / width;
            int x = at % width;
            int[] span = spans.get(y);
            if (span == null) {
                spans.put(y, new int[] {x, x});
            } else {
                span[0] = Math.min(span[0], x);
                span[1] = Math.max(span[1], x);
            }
        }
        int area = 0;
        for (int[] span : spans.values()) {
            area += span[1] - span[0] + 1;
        }
        return area;
    }

    /** How many of a patch's pixels lie on the picture's edge. */
    private static int onEdge(@NonNull int[] patch, int width, int height) {
        int count = 0;
        for (int at : patch) {
            int x = at % width;
            int y = at / width;
            if (x == 0 || y == 0 || x == width - 1 || y == height - 1) {
                count++;
            }
        }
        return count;
    }

    /** Otsu's threshold: the luma that best splits the picture into two shades. */
    @VisibleForTesting
    static int otsu(@NonNull int[] luma) {
        int[] histogram = new int[256];
        for (int value : luma) {
            histogram[value]++;
        }
        double total = luma.length;
        double sum = 0;
        for (int i = 0; i < 256; i++) {
            sum += i * (double) histogram[i];
        }
        double below = 0;
        double weight = 0;
        double bestSpread = -1;
        int best = 127;
        for (int t = 0; t < 256; t++) {
            weight += histogram[t];
            if (weight == 0) {
                continue;
            }
            double rest = total - weight;
            if (rest == 0) {
                break;
            }
            below += t * (double) histogram[t];
            double meanBelow = below / weight;
            double meanAbove = (sum - below) / rest;
            double spread = weight * rest * (meanBelow - meanAbove) * (meanBelow - meanAbove);
            if (spread > bestSpread) {
                bestSpread = spread;
                best = t;
            }
        }
        return best;
    }

    /**
     * The pixels of the patch of a mask that the picture's middle, or the nearest masked pixel
     * to it within a fifth of the picture, falls in, as indices; or null.
     */
    @Nullable
    private static int[] patchAtMiddle(@NonNull boolean[] mask, int width, int height) {
        int seed = -1;
        int reach = Math.max(width, height) / 5;
        double nearest = Double.MAX_VALUE;
        int cx = width / 2;
        int cy = height / 2;
        for (int y = Math.max(0, cy - reach); y <= Math.min(height - 1, cy + reach); y++) {
            for (int x = Math.max(0, cx - reach); x <= Math.min(width - 1, cx + reach); x++) {
                if (mask[y * width + x]) {
                    double d = Math.hypot(x - cx, y - cy);
                    if (d < nearest) {
                        nearest = d;
                        seed = y * width + x;
                    }
                }
            }
        }
        if (seed < 0) {
            return null;
        }
        boolean[] seen = new boolean[mask.length];
        int[] found = new int[mask.length];
        int count = 0;
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        queue.add(seed);
        seen[seed] = true;
        while (!queue.isEmpty()) {
            int at = queue.poll();
            found[count++] = at;
            int x = at % width;
            int y = at / width;
            int[] next = {x > 0 ? at - 1 : -1, x < width - 1 ? at + 1 : -1,
                    y > 0 ? at - width : -1, y < height - 1 ? at + width : -1};
            for (int n : next) {
                if (n >= 0 && !seen[n] && mask[n]) {
                    seen[n] = true;
                    queue.add(n);
                }
            }
        }
        return Arrays.copyOf(found, count);
    }

    /**
     * The four points of a patch's outline that enclose the most area, clockwise from the top
     * left, in pixels; or null for a patch too small to have four.
     */
    @Nullable
    private static float[] corners(@NonNull int[] patch, int width) {
        // Each row's ends are enough to find the outline's convex hull.
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (int at : patch) {
            minY = Math.min(minY, at / width);
            maxY = Math.max(maxY, at / width);
        }
        int rows = maxY - minY + 1;
        int[] left = new int[rows];
        int[] right = new int[rows];
        Arrays.fill(left, Integer.MAX_VALUE);
        Arrays.fill(right, Integer.MIN_VALUE);
        for (int at : patch) {
            int y = at / width - minY;
            int x = at % width;
            left[y] = Math.min(left[y], x);
            right[y] = Math.max(right[y], x);
        }
        List<float[]> points = new ArrayList<>();
        for (int y = 0; y < rows; y++) {
            if (left[y] <= right[y]) {
                points.add(new float[] {left[y], y + minY});
                points.add(new float[] {right[y] + 1, y + minY});
                points.add(new float[] {left[y], y + minY + 1});
                points.add(new float[] {right[y] + 1, y + minY + 1});
            }
        }
        List<float[]> hull = hull(points);
        if (hull.size() < 4) {
            return null;
        }
        // The largest quadrilateral on the hull: for each diagonal, the farthest point on
        // either side of it.
        int n = hull.size();
        double bestArea = -1;
        int[] best = null;
        for (int i = 0; i < n; i++) {
            for (int j = i + 2; j < n; j++) {
                int farA = -1;
                int farB = -1;
                double areaA = 0;
                double areaB = 0;
                for (int k = 0; k < n; k++) {
                    if (k == i || k == j) {
                        continue;
                    }
                    double area = triangle(hull.get(i), hull.get(j), hull.get(k));
                    if (k > i && k < j) {
                        if (Math.abs(area) > areaA) {
                            areaA = Math.abs(area);
                            farA = k;
                        }
                    } else if (Math.abs(area) > areaB) {
                        areaB = Math.abs(area);
                        farB = k;
                    }
                }
                if (farA >= 0 && farB >= 0 && areaA + areaB > bestArea) {
                    bestArea = areaA + areaB;
                    best = new int[] {i, farA, j, farB};
                }
            }
        }
        if (best == null) {
            return null;
        }
        float[][] quad = new float[4][];
        for (int i = 0; i < 4; i++) {
            quad[i] = hull.get(best[i]);
        }
        return clockwiseFromTopLeft(quad);
    }

    /** The convex hull of points, by Andrew's monotone chain, its points in order round it. */
    @NonNull
    private static List<float[]> hull(@NonNull List<float[]> points) {
        Collections.sort(points, (a, b) -> a[0] != b[0] ? Float.compare(a[0], b[0])
                : Float.compare(a[1], b[1]));
        List<float[]> hull = new ArrayList<>();
        for (int pass = 0; pass < 2; pass++) {
            int start = hull.size();
            for (int i = 0; i < points.size(); i++) {
                float[] p = points.get(pass == 0 ? i : points.size() - 1 - i);
                while (hull.size() >= start + 2 && turn(hull.get(hull.size() - 2),
                        hull.get(hull.size() - 1), p) <= 0) {
                    hull.remove(hull.size() - 1);
                }
                hull.add(p);
            }
            hull.remove(hull.size() - 1);
        }
        return hull;
    }

    private static double turn(@NonNull float[] o, @NonNull float[] a, @NonNull float[] b) {
        return (a[0] - o[0]) * (double) (b[1] - o[1]) - (a[1] - o[1]) * (double) (b[0] - o[0]);
    }

    private static double triangle(@NonNull float[] a, @NonNull float[] b, @NonNull float[] c) {
        return turn(a, b, c) / 2;
    }

    /** Four points as x, y pairs, clockwise as the screen draws, from the top left one. */
    @NonNull
    private static float[] clockwiseFromTopLeft(@NonNull float[][] quad) {
        float cx = 0;
        float cy = 0;
        for (float[] p : quad) {
            cx += p[0] / 4;
            cy += p[1] / 4;
        }
        final float mx = cx;
        final float my = cy;
        float[][] sorted = quad.clone();
        Arrays.sort(sorted, (a, b) -> Double.compare(Math.atan2(a[1] - my, a[0] - mx),
                Math.atan2(b[1] - my, b[0] - mx)));
        int first = 0;
        for (int i = 1; i < 4; i++) {
            if (sorted[i][0] + sorted[i][1] < sorted[first][0] + sorted[first][1]) {
                first = i;
            }
        }
        float[] out = new float[8];
        for (int i = 0; i < 4; i++) {
            float[] p = sorted[(first + i) % 4];
            out[i * 2] = p[0];
            out[i * 2 + 1] = p[1];
        }
        return out;
    }

    /** The area a quadrilateral of x, y pairs encloses. */
    private static double areaOf(@NonNull float[] quad) {
        double area = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            area += quad[i * 2] * quad[j * 2 + 1] - quad[j * 2] * quad[i * 2 + 1];
        }
        return Math.abs(area) / 2;
    }

    /** A copy no larger than {@link #SIZE} across, or the picture itself if it is already. */
    @NonNull
    private static Bitmap shrink(@NonNull Bitmap picture) {
        int longest = Math.max(picture.getWidth(), picture.getHeight());
        if (longest <= SIZE) {
            return picture;
        }
        float scale = SIZE / (float) longest;
        return Bitmap.createScaledBitmap(picture,
                Math.max(1, Math.round(picture.getWidth() * scale)),
                Math.max(1, Math.round(picture.getHeight() * scale)), true);
    }

    private static float clamp(float fraction) {
        return Math.max(0f, Math.min(1f, fraction));
    }
}
