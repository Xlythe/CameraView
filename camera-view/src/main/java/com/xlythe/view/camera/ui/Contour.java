package com.xlythe.view.camera.ui;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Traces the outlines of the objects in a mask, for an overlay to draw a line of light round and to
 * pull a loop or ring onto, and lines them up point for point.
 *
 * <p>The mask is averaged down to a grid of at most {@link #MAX_GRID} cells a side, so a 12 MP
 * mask costs about as much as a small one, and marching squares find where it crosses half
 * opacity, read between the grid's nodes so the outline is smooth rather than stepped. Only the
 * outside of each object is kept; a hole, such as the gap in a cup's handle, is left to the mask.
 * Each outline is then spaced evenly and lightly smoothed.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class Contour {
    /** The most cells the grid has along either side. */
    public static final int MAX_GRID = 256;
    /** Where an outline is drawn: half opacity, out of 255 summed over a cell. */
    private static final float ISO = 127.5f;
    /** How many times the outline is smoothed with a 1-2-1 filter after it is spaced evenly. */
    private static final int SMOOTHING_PASSES = 2;

    private Contour() {}

    /**
     * The outlines of the objects in a mask, biggest first.
     *
     * @param alpha the mask, one byte per pixel, row major
     * @param points how many evenly spaced points each outline is given
     * @param minAreaFraction outlines smaller than this fraction of the biggest are dropped, as
     *     specks
     * @param maxOutlines the most outlines returned
     * @return each outline's points, x then y, in the mask's pixels, clockwise on screen
     */
    @WorkerThread
    @NonNull
    public static List<float[]> trace(@NonNull byte[] alpha, int width, int height, int points,
            float minAreaFraction, int maxOutlines) {
        List<float[]> outlines = new ArrayList<>();
        if (width <= 0 || height <= 0 || points < 3) {
            return outlines;
        }
        int block = block(width, height);
        int gridWidth = (width + block - 1) / block;
        int gridHeight = (height + block - 1) / block;
        // A border of clear nodes all round closes every outline, even one touching the edge.
        int nodesX = gridWidth + 2;
        int nodesY = gridHeight + 2;
        float[] values = new float[nodesX * nodesY];
        average(alpha, width, height, block, gridWidth, gridHeight, values, nodesX);

        List<float[]> raw = march(values, nodesX, nodesY);
        final List<float[]> outer = new ArrayList<>();
        final List<Float> areas = new ArrayList<>();
        for (float[] outline : raw) {
            float area = signedArea(outline, outline.length / 2);
            if (area > 0) {
                outer.add(outline);
                areas.add(area);
            }
        }
        if (outer.isEmpty()) {
            return outlines;
        }
        Integer[] order = new Integer[outer.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                return Float.compare(areas.get(b), areas.get(a));
            }
        });
        float biggest = areas.get(order[0]);
        for (Integer index : order) {
            if (outlines.size() >= maxOutlines
                    || areas.get(index) < biggest * minAreaFraction) {
                break;
            }
            float[] outline = outer.get(index);
            // Grid nodes sit at the middle of their blocks, one node in from the border.
            for (int i = 0; i < outline.length; i += 2) {
                outline[i] = Math.min(width, Math.max(0, (outline[i] - 0.5f) * block));
                outline[i + 1] = Math.min(height, Math.max(0, (outline[i + 1] - 0.5f) * block));
            }
            float[] even = resample(outline, outline.length / 2, true, points);
            smooth(even, points, SMOOTHING_PASSES);
            outlines.add(even);
        }
        return outlines;
    }

    /** How many pixels of the mask each cell of the grid covers, across and down. */
    public static int block(int width, int height) {
        return Math.max(1, (int) Math.ceil(Math.max(width, height) / (double) MAX_GRID));
    }

    /**
     * How much of each point of an outline is drawn: none where it runs along the picture's edge,
     * since there the object carries on out of the picture rather than ending, and all elsewhere.
     */
    @NonNull
    public static float[] visibility(@NonNull float[] outline, int width, int height) {
        float margin = block(width, height) * 0.75f + 1f;
        float[] visible = new float[outline.length / 2];
        for (int i = 0; i < visible.length; i++) {
            float x = outline[i * 2];
            float y = outline[i * 2 + 1];
            boolean edge = x < margin || y < margin || x > width - margin || y > height - margin;
            visible[i] = edge ? 0f : 1f;
        }
        return visible;
    }

    /** Averages the mask over each block into the grid, inside its border of clear nodes. */
    private static void average(@NonNull byte[] alpha, int width, int height, int block,
            int gridWidth, int gridHeight, @NonNull float[] values, int nodesX) {
        for (int gy = 0; gy < gridHeight; gy++) {
            int y0 = gy * block;
            int y1 = Math.min(height, y0 + block);
            for (int gx = 0; gx < gridWidth; gx++) {
                int x0 = gx * block;
                int x1 = Math.min(width, x0 + block);
                int sum = 0;
                for (int y = y0; y < y1; y++) {
                    int row = y * width;
                    for (int x = x0; x < x1; x++) {
                        sum += alpha[row + x] & 0xFF;
                    }
                }
                values[(gy + 1) * nodesX + gx + 1] = sum / (float) ((y1 - y0) * (x1 - x0));
            }
        }
    }

    /**
     * Marching squares over the grid: every closed line where it crosses {@link #ISO}, in the
     * grid's nodes. Each piece is walked with the inside on its right, so an object's outside runs
     * clockwise on screen and a hole's runs the other way.
     */
    @NonNull
    public static List<float[]> march(@NonNull float[] values, int nodesX, int nodesY) {
        // Edge ids: horizontal edges, from node (x, y) to (x + 1, y), come first; then vertical
        // edges, from (x, y) to (x, y + 1).
        int horizontal = nodesX * nodesY;
        int[] next = new int[horizontal * 2];
        Arrays.fill(next, -1);
        for (int y = 0; y < nodesY - 1; y++) {
            for (int x = 0; x < nodesX - 1; x++) {
                float tl = values[y * nodesX + x];
                float tr = values[y * nodesX + x + 1];
                float br = values[(y + 1) * nodesX + x + 1];
                float bl = values[(y + 1) * nodesX + x];
                int index = (tl > ISO ? 8 : 0) | (tr > ISO ? 4 : 0) | (br > ISO ? 2 : 0)
                        | (bl > ISO ? 1 : 0);
                int top = y * nodesX + x;
                int bottom = (y + 1) * nodesX + x;
                int left = horizontal + y * nodesX + x;
                int right = horizontal + y * nodesX + x + 1;
                switch (index) {
                    case 1: next[left] = bottom; break;
                    case 2: next[bottom] = right; break;
                    case 3: next[left] = right; break;
                    case 4: next[right] = top; break;
                    case 6: next[bottom] = top; break;
                    case 7: next[left] = top; break;
                    case 8: next[top] = left; break;
                    case 9: next[top] = bottom; break;
                    case 11: next[top] = right; break;
                    case 12: next[right] = left; break;
                    case 13: next[right] = bottom; break;
                    case 14: next[bottom] = left; break;
                    case 5:
                    case 10: {
                        // A saddle: the cell's middle says whether the two inside corners join.
                        boolean joined = (tl + tr + br + bl) / 4f > ISO;
                        if (index == 5) {
                            // Top right and bottom left are inside.
                            if (joined) {
                                next[left] = top;
                                next[right] = bottom;
                            } else {
                                next[right] = top;
                                next[left] = bottom;
                            }
                        } else {
                            // Top left and bottom right are inside.
                            if (joined) {
                                next[top] = right;
                                next[bottom] = left;
                            } else {
                                next[top] = left;
                                next[bottom] = right;
                            }
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
        }
        List<float[]> outlines = new ArrayList<>();
        boolean[] visited = new boolean[next.length];
        float[] scratch = new float[64];
        for (int start = 0; start < next.length; start++) {
            if (next[start] < 0 || visited[start]) {
                continue;
            }
            int count = 0;
            int edge = start;
            while (edge >= 0 && !visited[edge]) {
                visited[edge] = true;
                if (count * 2 + 2 > scratch.length) {
                    float[] grown = new float[scratch.length * 2];
                    System.arraycopy(scratch, 0, grown, 0, count * 2);
                    scratch = grown;
                }
                crossing(values, nodesX, horizontal, edge, scratch, count * 2);
                count++;
                edge = next[edge];
            }
            if (edge == start && count >= 3) {
                float[] outline = new float[count * 2];
                System.arraycopy(scratch, 0, outline, 0, count * 2);
                outlines.add(outline);
            }
        }
        return outlines;
    }

    /** Where along an edge the grid crosses {@link #ISO}, read between its two nodes. */
    private static void crossing(@NonNull float[] values, int nodesX, int horizontal, int edge,
            @NonNull float[] out, int at) {
        boolean vertical = edge >= horizontal;
        int node = vertical ? edge - horizontal : edge;
        int x = node % nodesX;
        int y = node / nodesX;
        float a = values[node];
        float b = values[vertical ? node + nodesX : node + 1];
        float t = a == b ? 0.5f : (ISO - a) / (b - a);
        t = Math.max(0f, Math.min(1f, t));
        out[at] = vertical ? x : x + t;
        out[at + 1] = vertical ? y + t : y;
    }

    /**
     * Twice the area a closed line encloses, positive when it runs clockwise on screen, where y
     * grows downwards.
     */
    public static float signedArea(@NonNull float[] points, int count) {
        double sum = 0;
        for (int i = 0; i < count; i++) {
            int j = (i + 1) % count;
            sum += (double) points[i * 2] * points[j * 2 + 1]
                    - (double) points[j * 2] * points[i * 2 + 1];
        }
        return (float) sum;
    }

    /**
     * A line given {@code out} evenly spaced points along it.
     *
     * @param closed whether the line runs from its last point back to its first
     */
    @NonNull
    public static float[] resample(@NonNull float[] points, int count, boolean closed, int out) {
        float[] result = new float[out * 2];
        if (count == 0) {
            return result;
        }
        int segments = closed ? count : count - 1;
        double length = 0;
        for (int i = 0; i < segments; i++) {
            length += distance(points, i, (i + 1) % count);
        }
        if (segments <= 0 || length == 0) {
            for (int i = 0; i < out; i++) {
                result[i * 2] = points[0];
                result[i * 2 + 1] = points[1];
            }
            return result;
        }
        double step = length / (closed ? out : out - 1);
        int segment = 0;
        double walked = 0;
        double segmentLength = distance(points, 0, 1 % count);
        for (int i = 0; i < out; i++) {
            double target = i * step;
            while (segment < segments - 1 && walked + segmentLength < target) {
                walked += segmentLength;
                segment++;
                segmentLength = distance(points, segment, (segment + 1) % count);
            }
            double t = segmentLength == 0 ? 0 : (target - walked) / segmentLength;
            t = Math.max(0, Math.min(1, t));
            int a = segment;
            int b = (segment + 1) % count;
            result[i * 2] = (float) (points[a * 2] + (points[b * 2] - points[a * 2]) * t);
            result[i * 2 + 1] =
                    (float) (points[a * 2 + 1] + (points[b * 2 + 1] - points[a * 2 + 1]) * t);
        }
        return result;
    }

    /** Smooths a closed line in place with a 1-2-1 filter, {@code passes} times. */
    public static void smooth(@NonNull float[] points, int count, int passes) {
        float[] copy = new float[count * 2];
        for (int pass = 0; pass < passes; pass++) {
            System.arraycopy(points, 0, copy, 0, count * 2);
            for (int i = 0; i < count; i++) {
                int before = (i + count - 1) % count;
                int after = (i + 1) % count;
                points[i * 2] = (copy[before * 2] + 2 * copy[i * 2] + copy[after * 2]) / 4f;
                points[i * 2 + 1] =
                        (copy[before * 2 + 1] + 2 * copy[i * 2 + 1] + copy[after * 2 + 1]) / 4f;
            }
        }
    }

    /**
     * Turns and, if need be, reverses an outline so that each of its points lies close to the
     * point of a loop with the same index, which is what lets the loop be pulled onto it point by
     * point without crossing itself.
     *
     * @param loop the loop's points, x then y, as many as the outline's
     * @return the outline, starting where it best matches the loop's first point, running the
     *     loop's way round
     */
    @NonNull
    public static float[] alignTo(@NonNull float[] loop, @NonNull float[] outline) {
        int count = outline.length / 2;
        float[] turned = new float[outline.length];
        boolean reverse = (signedArea(loop, loop.length / 2) > 0)
                != (signedArea(outline, count) > 0);
        float[] source = outline;
        if (reverse) {
            source = new float[outline.length];
            for (int i = 0; i < count; i++) {
                source[i * 2] = outline[(count - 1 - i) * 2];
                source[i * 2 + 1] = outline[(count - 1 - i) * 2 + 1];
            }
        }
        int best = 0;
        double bestCost = Double.MAX_VALUE;
        for (int shift = 0; shift < count; shift++) {
            double cost = 0;
            for (int i = 0; i < count && cost < bestCost; i++) {
                int j = ((i + shift) % count) * 2;
                double dx = loop[i * 2] - source[j];
                double dy = loop[i * 2 + 1] - source[j + 1];
                cost += dx * dx + dy * dy;
            }
            if (cost < bestCost) {
                bestCost = cost;
                best = shift;
            }
        }
        for (int i = 0; i < count; i++) {
            int j = ((i + best) % count) * 2;
            turned[i * 2] = source[j];
            turned[i * 2 + 1] = source[j + 1];
        }
        return turned;
    }

    private static double distance(@NonNull float[] points, int a, int b) {
        return Math.hypot(points[b * 2] - points[a * 2], points[b * 2 + 1] - points[a * 2 + 1]);
    }
}
