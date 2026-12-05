package com.xlythe.view.camera.edit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * The geometry behind picking an object out of a picture: the subjects a segmentation mask holds,
 * which of them a tap or a loop means, and the picture-sized mask that follows.
 *
 * <p>The segmentation mask is a grid of confidences, usually far coarser than the picture. Its
 * cells above one half are the subject, and the subject splits into the separate objects it
 * holds, each a group of touching cells, so two people standing apart are two objects. A tap
 * picks the object under it, or the nearest within reach of a finger. A loop picks the objects
 * mostly inside it, whole, so a loose circle takes the whole person; with none inside, it cuts out
 * exactly what it encloses.</p>
 *
 * <p>The picture-sized mask reads the grid between its cells, so its edge is as smooth as the
 * model's, and fades over the confidences between {@link #EDGE_LOW} and {@link #EDGE_HIGH}.</p>
 */
final class SelectionMath {
    /** The confidence at and above which a cell is the subject. */
    static final float SUBJECT = 0.5f;
    /** At and below this confidence a pixel of the mask is clear. */
    static final float EDGE_LOW = 0.3f;
    /** At and above this confidence a pixel of the mask is solid. */
    static final float EDGE_HIGH = 0.7f;
    /**
     * How far from a tap, as a fraction of the grid's diagonal, an object may be and still be the
     * one meant: about the width of a fingertip on a phone showing the whole picture.
     */
    static final float TAP_REACH = 0.04f;
    /** How much of an object a loop has to enclose to take it. */
    static final float LOOP_SHARE = 0.5f;

    private SelectionMath() {}

    /**
     * Labels each object in a grid: 0 for the background, and 1 and up for each group of subject
     * cells that touch along an edge.
     *
     * @return the labels, row major, the grid's size
     */
    @NonNull
    static int[] label(@NonNull float[] confidence, int width, int height) {
        int[] labels = new int[width * height];
        int next = 0;
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (int start = 0; start < labels.length; start++) {
            if (labels[start] != 0 || !(confidence[start] >= SUBJECT)) {
                continue;
            }
            next++;
            labels[start] = next;
            queue.add(start);
            while (!queue.isEmpty()) {
                int cell = queue.poll();
                int x = cell % width;
                int y = cell / width;
                if (x > 0) visit(cell - 1, next, confidence, labels, queue);
                if (x < width - 1) visit(cell + 1, next, confidence, labels, queue);
                if (y > 0) visit(cell - width, next, confidence, labels, queue);
                if (y < height - 1) visit(cell + width, next, confidence, labels, queue);
            }
        }
        return labels;
    }

    private static void visit(int cell, int label, float[] confidence, int[] labels,
            ArrayDeque<Integer> queue) {
        if (labels[cell] == 0 && confidence[cell] >= SUBJECT) {
            labels[cell] = label;
            queue.add(cell);
        }
    }

    /**
     * The object a tap means: the one under it, or else the nearest within {@link #TAP_REACH}.
     *
     * @param x the tap, in the grid's own units, where a cell is one wide
     * @param y the tap, in the grid's own units
     * @return its label, or 0 for none
     */
    static int objectAt(@NonNull int[] labels, int width, int height, float x, float y) {
        int cellX = clamp((int) Math.floor(x), 0, width - 1);
        int cellY = clamp((int) Math.floor(y), 0, height - 1);
        int under = labels[cellY * width + cellX];
        if (under != 0) {
            return under;
        }
        double reach = TAP_REACH * Math.hypot(width, height);
        int radius = (int) Math.ceil(reach);
        int nearest = 0;
        double nearestDistance = Double.MAX_VALUE;
        for (int cy = Math.max(0, cellY - radius); cy <= Math.min(height - 1, cellY + radius); cy++) {
            for (int cx = Math.max(0, cellX - radius); cx <= Math.min(width - 1, cellX + radius); cx++) {
                int label = labels[cy * width + cx];
                if (label == 0) {
                    continue;
                }
                double distance = Math.hypot(cx + 0.5 - x, cy + 0.5 - y);
                if (distance <= reach && distance < nearestDistance) {
                    nearest = label;
                    nearestDistance = distance;
                }
            }
        }
        return nearest;
    }

    /**
     * The objects a loop means: each with at least {@link #LOOP_SHARE} of its cells inside it.
     *
     * @param loop the loop's points, x then y, in the grid's own units
     * @return whether each label is taken, indexed by label; index 0, the background, never is
     */
    @NonNull
    static boolean[] objectsWithin(@NonNull int[] labels, int width, int height,
            @NonNull float[] loop) {
        int count = 0;
        for (int label : labels) {
            count = Math.max(count, label);
        }
        int[] inside = new int[count + 1];
        int[] total = new int[count + 1];
        boolean[] enclosed = fill(loop, width, height);
        for (int cell = 0; cell < labels.length; cell++) {
            int label = labels[cell];
            if (label != 0) {
                total[label]++;
                if (enclosed[cell]) {
                    inside[label]++;
                }
            }
        }
        boolean[] taken = new boolean[count + 1];
        for (int label = 1; label <= count; label++) {
            taken[label] = inside[label] >= LOOP_SHARE * total[label];
        }
        return taken;
    }

    /**
     * The middle of a loop: the centre of the area it encloses, which for a loop drawn around an
     * object is on the object. A loop that encloses no area gives the mean of its points.
     *
     * @param loop the loop's points, x then y; it closes from the last back to the first
     * @return the middle, x then y
     */
    @NonNull
    static float[] centroid(@NonNull float[] loop) {
        int points = loop.length / 2;
        double area = 0;
        double x = 0;
        double y = 0;
        for (int i = 0; i < points; i++) {
            int j = (i + 1) % points;
            double cross = (double) loop[i * 2] * loop[j * 2 + 1]
                    - (double) loop[j * 2] * loop[i * 2 + 1];
            area += cross;
            x += (loop[i * 2] + loop[j * 2]) * cross;
            y += (loop[i * 2 + 1] + loop[j * 2 + 1]) * cross;
        }
        if (Math.abs(area) < 1e-6) {
            double meanX = 0;
            double meanY = 0;
            for (int i = 0; i < points; i++) {
                meanX += loop[i * 2];
                meanY += loop[i * 2 + 1];
            }
            return points == 0 ? new float[] {0f, 0f}
                    : new float[] {(float) (meanX / points), (float) (meanY / points)};
        }
        return new float[] {(float) (x / (3 * area)), (float) (y / (3 * area))};
    }

    /**
     * Which pixels of a grid a closed loop encloses, by the even-odd rule, testing each pixel's
     * centre. One scanline at a time, so a picture's worth of pixels costs one pass and not one
     * test against the loop each.
     *
     * @param loop the loop's points, x then y; it closes from the last back to the first
     * @return one flag per pixel, row major
     */
    @NonNull
    static boolean[] fill(@NonNull float[] loop, int width, int height) {
        boolean[] inside = new boolean[width * height];
        int points = loop.length / 2;
        if (points < 3) {
            return inside;
        }
        float[] crossings = new float[points];
        for (int y = 0; y < height; y++) {
            float centreY = y + 0.5f;
            int found = 0;
            for (int i = 0; i < points; i++) {
                float x0 = loop[2 * i];
                float y0 = loop[2 * i + 1];
                float x1 = loop[2 * ((i + 1) % points)];
                float y1 = loop[2 * ((i + 1) % points) + 1];
                // Half-open, so a vertex on the scanline is counted once.
                if ((y0 <= centreY) != (y1 <= centreY)) {
                    crossings[found++] = x0 + (centreY - y0) / (y1 - y0) * (x1 - x0);
                }
            }
            Arrays.sort(crossings, 0, found);
            for (int i = 0; i + 1 < found; i += 2) {
                int from = Math.max(0, (int) Math.ceil(crossings[i] - 0.5f));
                int to = Math.min(width - 1, (int) Math.floor(crossings[i + 1] - 0.5f));
                for (int x = from; x <= to; x++) {
                    inside[y * width + x] = true;
                }
            }
        }
        return inside;
    }

    /**
     * Makes the picture-sized mask of the objects taken, one alpha a pixel, by reading the grid
     * between its cells.
     *
     * @param taken whether each label is taken, from {@link #objectsWithin}, or null to take only
     *     {@code onlyLabel}
     * @param onlyLabel the one label taken when {@code taken} is null
     * @return one alpha a pixel, 0 to 255, row major
     */
    @NonNull
    static byte[] pictureMask(@NonNull float[] confidence, @NonNull int[] labels, int gridWidth,
            int gridHeight, @Nullable boolean[] taken, int onlyLabel, int pictureWidth,
            int pictureHeight) {
        byte[] alpha = new byte[pictureWidth * pictureHeight];
        float scaleX = (float) gridWidth / pictureWidth;
        float scaleY = (float) gridHeight / pictureHeight;
        for (int y = 0; y < pictureHeight; y++) {
            // The pixel's centre, in the grid's units, less half a cell to sit between centres.
            float gy = (y + 0.5f) * scaleY - 0.5f;
            int y0 = clamp((int) Math.floor(gy), 0, gridHeight - 1);
            int y1 = Math.min(y0 + 1, gridHeight - 1);
            float fy = clamp01(gy - y0);
            for (int x = 0; x < pictureWidth; x++) {
                float gx = (x + 0.5f) * scaleX - 0.5f;
                int x0 = clamp((int) Math.floor(gx), 0, gridWidth - 1);
                int x1 = Math.min(x0 + 1, gridWidth - 1);
                float fx = clamp01(gx - x0);
                int a = y0 * gridWidth + x0;
                int b = y0 * gridWidth + x1;
                int c = y1 * gridWidth + x0;
                int d = y1 * gridWidth + x1;
                // Only near an object that was taken; another object's edge stays clear.
                if (!isTaken(labels[a], taken, onlyLabel) && !isTaken(labels[b], taken, onlyLabel)
                        && !isTaken(labels[c], taken, onlyLabel)
                        && !isTaken(labels[d], taken, onlyLabel)) {
                    continue;
                }
                float value = (confidenceOf(confidence, labels, a, taken, onlyLabel) * (1 - fx)
                        + confidenceOf(confidence, labels, b, taken, onlyLabel) * fx) * (1 - fy)
                        + (confidenceOf(confidence, labels, c, taken, onlyLabel) * (1 - fx)
                        + confidenceOf(confidence, labels, d, taken, onlyLabel) * fx) * fy;
                alpha[y * pictureWidth + x] = (byte) Math.round(255 * clamp01(
                        (value - EDGE_LOW) / (EDGE_HIGH - EDGE_LOW)));
            }
        }
        return alpha;
    }

    /**
     * A cell's confidence for the mask: its own where it belongs to a taken object or to none,
     * and nothing where it belongs to an object left out, so two objects that nearly touch do
     * not bleed into each other.
     */
    private static float confidenceOf(float[] confidence, int[] labels, int cell,
            @Nullable boolean[] taken, int onlyLabel) {
        int label = labels[cell];
        if (label != 0 && !isTaken(label, taken, onlyLabel)) {
            return 0f;
        }
        return confidence[cell];
    }

    private static boolean isTaken(int label, @Nullable boolean[] taken, int onlyLabel) {
        if (label == 0) {
            return false;
        }
        return taken == null ? label == onlyLabel : label < taken.length && taken[label];
    }

    /** Whether any label is taken. */
    static boolean anyTaken(@NonNull boolean[] taken) {
        for (boolean each : taken) {
            if (each) {
                return true;
            }
        }
        return false;
    }

    /**
     * The smallest rectangle holding every pixel of a mask that is not clear.
     *
     * @return left, top, right and bottom, right and bottom exclusive, or null for an empty mask
     */
    @Nullable
    static int[] bounds(@NonNull byte[] alpha, int width, int height) {
        int left = width;
        int top = height;
        int right = -1;
        int bottom = -1;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (alpha[y * width + x] != 0) {
                    left = Math.min(left, x);
                    right = Math.max(right, x);
                    top = Math.min(top, y);
                    bottom = Math.max(bottom, y);
                }
            }
        }
        return right < 0 ? null : new int[] {left, top, right + 1, bottom + 1};
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }
}
