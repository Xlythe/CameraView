package com.xlythe.view.camera.viewer;

import android.graphics.Rect;

import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which tiles a tiled picture wants decoded, most urgent first, and never more than its budget
 * holds.
 *
 * <ol>
 *   <li>What is on screen, at the detail the scale needs, nearest the middle first. A zoom's
 *       target comes before it: the levels a zoom passes through show for a frame or two, the
 *       one it lands on for good.</li>
 *   <li>While a zoom moves, the next coarser level under what is on screen, so zooming out shows
 *       detail rather than the low-resolution copy alone.</li>
 *   <li>A ring one tile wide around the screen, and the screen's worth of picture a moving view
 *       is heading for, nearest where it will be first. These are fetched before they are
 *       needed, so a pan or a fling shows tiles that have already landed.</li>
 * </ol>
 *
 * <p>The budget is filled in that order and what does not fit is left out, so nothing ahead of
 * the screen ever takes the place of anything on it.</p>
 */
final class TilePlan {
    /** On screen, or where a zoom will land. */
    static final int ON_SCREEN = 0;

    /** The next coarser level under the screen, while a zoom moves. */
    static final int COARSER = 1;

    /** Around the screen, or where it is heading. */
    static final int AHEAD = 2;

    /** Not wanted at all. */
    static final int NOT_WANTED = -1;

    /** How urgently a tile is wanted. */
    @IntDef({NOT_WANTED, ON_SCREEN, COARSER, AHEAD})
    @Retention(RetentionPolicy.SOURCE)
    @interface Priority {}

    /** How far ahead of a moving view tiles are fetched: where it will be this many ms on. */
    static final long LOOK_AHEAD_MILLIS = 300;

    /** The tiles wanted, most urgent first. */
    @NonNull
    final List<Long> keys = new ArrayList<>();

    /** Where each wanted tile comes in {@link #keys}. */
    private final Map<Long, Integer> mOrder = new HashMap<>();

    /** Each wanted tile's {@link Priority}. */
    private final Map<Long, Integer> mPriority = new HashMap<>();

    /** The detail what is on screen is shown at, or 0 when the low-resolution copy is enough. */
    int sampleSize;

    /** How many pixels every wanted tile decodes to. */
    long pixels;

    private TilePlan() {}

    /** Whether a tile is wanted at all. */
    boolean wants(long key) {
        return mOrder.containsKey(key);
    }

    /** Where a tile comes, most urgent first; past the end for one not wanted. */
    int orderOf(long key) {
        Integer order = mOrder.get(key);
        return order == null ? Integer.MAX_VALUE : order;
    }

    /** How urgently a tile is wanted, or {@link #NOT_WANTED}. */
    @Priority
    int priorityOf(long key) {
        Integer priority = mPriority.get(key);
        return priority == null ? NOT_WANTED : priority;
    }

    /** Whether a tile is wanted for the screen, as it is now or where a zoom lands. */
    boolean isOnScreen(long key) {
        return priorityOf(key) == ON_SCREEN;
    }

    /**
     * Plans the tiles for a picture as the viewport shows it.
     *
     * @param width the stored picture's width
     * @param height its height
     * @param baseSampleSize the low-resolution copy's sample size: no tile is coarser
     * @param budget the most pixels the tiles may decode to together
     * @param aheadX how far across the screen's window on the upright picture will have moved
     *     in {@link #LOOK_AHEAD_MILLIS}, in picture pixels; 0 when it is still
     * @param aheadY and down
     * @param zoomTarget where a zoom under way will leave the viewport, or null
     * @param zooming whether a zoom is under way, by pinch or by animation
     */
    @MainThread
    @NonNull
    static TilePlan plan(@NonNull Viewport viewport, @NonNull Orientation orientation, int width,
            int height, int baseSampleSize, long budget, double aheadX, double aheadY,
            @Nullable Viewport zoomTarget, boolean zooming) {
        TilePlan plan = new TilePlan();
        Set<Long> scratch = new LinkedHashSet<>();
        double[] window = viewport.window();
        int sampleSize = levelFor(viewport.getScale(), window, viewport.wraps(), orientation,
                width, height, baseSampleSize, budget, scratch);
        if (sampleSize == 0) {
            return plan;
        }
        plan.sampleSize = sampleSize;

        if (zoomTarget != null) {
            double[] target = zoomTarget.window();
            int targetSize = levelFor(zoomTarget.getScale(), target, zoomTarget.wraps(),
                    orientation, width, height, baseSampleSize, budget, scratch);
            if (targetSize != 0 && targetSize != sampleSize) {
                plan.add(scratch, ON_SCREEN, centre(target), orientation, width, height,
                        viewport.wraps(), budget);
            }
        }
        scratch.clear();
        cover(window, 0, viewport.wraps(), orientation, sampleSize, width, height, scratch);
        plan.add(scratch, ON_SCREEN, centre(window), orientation, width, height,
                viewport.wraps(), budget);

        if (zooming && sampleSize * 2 < baseSampleSize) {
            scratch.clear();
            cover(window, 0, viewport.wraps(), orientation, sampleSize * 2, width, height,
                    scratch);
            plan.add(scratch, COARSER, centre(window), orientation, width, height,
                    viewport.wraps(), budget);
        }

        // A ring a tile wide, and the window where it is heading, at most a screen away.
        double across = window[2] - window[0];
        double down = window[3] - window[1];
        double dx = Math.max(-across, Math.min(across, aheadX));
        double dy = Math.max(-down, Math.min(down, aheadY));
        double[] ahead = {window[0] + dx, window[1] + dy, window[2] + dx, window[3] + dy};
        scratch.clear();
        cover(window, Tiles.TILE_SIZE * sampleSize, viewport.wraps(), orientation, sampleSize,
                width, height, scratch);
        cover(ahead, 0, viewport.wraps(), orientation, sampleSize, width, height, scratch);
        plan.add(scratch, AHEAD, centre(ahead), orientation, width, height, viewport.wraps(),
                budget);
        return plan;
    }

    /**
     * The sample size the screen's window needs at a scale: the sharpest that fits the budget,
     * or 0 when none sharper than the low-resolution copy does.
     *
     * @param keys left holding that level's tiles
     */
    private static int levelFor(float scale, @NonNull double[] window, boolean wraps,
            @NonNull Orientation orientation, int width, int height, int baseSampleSize,
            long budget, @NonNull Set<Long> keys) {
        int sampleSize = Tiles.sampleSize(scale);
        while (sampleSize < baseSampleSize) {
            keys.clear();
            long pixels = cover(window, 0, wraps, orientation, sampleSize, width, height, keys);
            if (pixels <= budget) {
                return sampleSize;
            }
            // Too many to hold at this detail: a level coarser instead.
            sampleSize *= 2;
        }
        keys.clear();
        return 0;
    }

    /**
     * Adds the tiles covering a window on the upright picture, grown by a margin on every side.
     * A picture that wraps carries a window that runs off one end on round its other.
     *
     * @param window left, top, right and bottom in upright picture pixels; may run off it
     * @return how many pixels the tiles added decode to
     */
    static long cover(@NonNull double[] window, double margin, boolean wraps,
            @NonNull Orientation orientation, int sampleSize, int width, int height,
            @NonNull Set<Long> keys) {
        double uprightWidth = orientation.getWidth();
        double uprightHeight = orientation.getHeight();
        double top = Math.max(0, window[1] - margin);
        double bottom = Math.min(uprightHeight, window[3] + margin);
        if (bottom <= top) {
            return 0;
        }
        double left = window[0] - margin;
        double right = window[2] + margin;
        List<double[]> spans = new ArrayList<>(2);
        if (!wraps) {
            spans.add(new double[] {Math.max(0, left), Math.min(uprightWidth, right)});
        } else if (right - left >= uprightWidth) {
            spans.add(new double[] {0, uprightWidth});
        } else {
            double start = left - Math.floor(left / uprightWidth) * uprightWidth;
            double end = start + (right - left);
            spans.add(new double[] {start, Math.min(uprightWidth, end)});
            if (end > uprightWidth) {
                spans.add(new double[] {0, end - uprightWidth});
            }
        }
        long pixels = 0;
        for (double[] span : spans) {
            if (span[1] <= span[0]) {
                continue;
            }
            double[] stored = orientation.toStored(span[0], top, span[1], bottom);
            pixels += Tiles.covering(stored[0], stored[1], stored[2], stored[3], sampleSize,
                    width, height, keys);
        }
        return pixels;
    }

    /** A window's middle. */
    @NonNull
    private static double[] centre(@NonNull double[] window) {
        return new double[] {(window[0] + window[2]) / 2, (window[1] + window[3]) / 2};
    }

    /**
     * Adds tiles not yet wanted, nearest a point first, for as long as they fit the budget.
     *
     * @param point where the tiles are wanted most, on the upright picture
     */
    private void add(@NonNull Set<Long> candidates, @Priority int priority,
            @NonNull double[] point, @NonNull Orientation orientation, final int width,
            final int height, boolean wraps, long budget) {
        List<Long> fresh = new ArrayList<>();
        for (Long key : candidates) {
            if (!mOrder.containsKey(key)) {
                fresh.add(key);
            }
        }
        double[] stored = orientation.toStored(point[0], point[1], point[0], point[1]);
        final double x = stored[0];
        final double y = stored[1];
        // Round a picture that wraps, distance across is the shorter way round.
        final double period = wraps && orientation.getWidth() == width ? width : 0;
        Collections.sort(fresh, new Comparator<Long>() {
            @Override
            public int compare(Long a, Long b) {
                return Double.compare(distance(a), distance(b));
            }

            private double distance(long key) {
                Rect region = Tiles.region(key, width, height);
                double dx = Math.abs(region.exactCenterX() - x);
                if (period > 0) {
                    dx = Math.min(dx, period - dx);
                }
                double dy = region.exactCenterY() - y;
                return dx * dx + dy * dy;
            }
        });
        for (Long key : fresh) {
            long decoded = Tiles.decodedPixels(key, width, height);
            if (pixels + decoded > budget) {
                return;
            }
            pixels += decoded;
            mOrder.put(key, keys.size());
            mPriority.put(key, priority);
            keys.add(key);
        }
    }
}
