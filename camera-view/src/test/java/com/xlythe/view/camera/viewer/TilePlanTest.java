package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.exifinterface.media.ExifInterface;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Which tiles the viewer wants, in what order: the screen, then for a zoom the level under it,
 * then a ring around it leaning the way the view moves, all within the budget.
 */
@RunWith(RobolectricTestRunner.class)
public class TilePlanTest {
    /** A square view. */
    private static final int VIEW = 1000;

    /** A square picture, 8192 on a side: 16 x 16 tiles at full detail. */
    private static final int PICTURE = 8192;

    /** One full tile's pixels. */
    private static final long TILE = (long) Tiles.TILE_SIZE * Tiles.TILE_SIZE;

    /** Room for every tile there is. */
    private static final long PLENTY = Long.MAX_VALUE / 4;

    /** What the low-resolution copy of the picture is decoded at, in a 1000 x 1000 view. */
    private static final int BASE = 16;

    private static final Orientation UPRIGHT =
            Orientation.of(ExifInterface.ORIENTATION_NORMAL, PICTURE, PICTURE);

    /**
     * Still, at full detail, the screen comes first, nearest its middle first, then a ring a tile
     * wide around it, all at the screen's detail.
     */
    @Test
    public void aRingAroundTheScreenComesAfterIt() {
        // The window is 2048 to 3048 each way: tiles 4 and 5, and the ring 3 to 6.
        Viewport viewport = viewport(2548, 2548, 1f, false);
        TilePlan plan = TilePlan.plan(viewport, UPRIGHT, PICTURE, PICTURE, BASE, PLENTY, 0, 0,
                null, false);

        assertEquals(1, plan.sampleSize);
        assertEquals(16, plan.keys.size());
        Set<Long> screen = keys(1, 4, 5, 4, 5);
        for (int i = 0; i < plan.keys.size(); i++) {
            long key = plan.keys.get(i);
            assertEquals(1, Tiles.sampleSizeOf(key));
            if (i < 4) {
                assertTrue(screen.contains(key));
                assertEquals(TilePlan.ON_SCREEN, plan.priorityOf(key));
            } else {
                assertFalse(screen.contains(key));
                assertEquals(TilePlan.AHEAD, plan.priorityOf(key));
            }
            assertEquals(i, plan.orderOf(key));
        }
        assertEquals(keys(1, 3, 6, 3, 6), new LinkedHashSet<>(plan.keys));
        assertEquals(16 * TILE, plan.pixels);
    }

    /** What does not fit the budget is left out, from the end: the screen is always whole. */
    @Test
    public void theBudgetCutsTheRingNeverTheScreen() {
        Viewport viewport = viewport(2548, 2548, 1f, false);
        TilePlan plan = TilePlan.plan(viewport, UPRIGHT, PICTURE, PICTURE, BASE, 6 * TILE, 0, 0,
                null, false);

        assertEquals(6, plan.keys.size());
        assertTrue(plan.pixels <= 6 * TILE);
        for (long key : keys(1, 4, 5, 4, 5)) {
            assertTrue(plan.isOnScreen(key));
        }
        // A budget too small for the screen at full detail shows it a level coarser instead.
        TilePlan coarser = TilePlan.plan(viewport, UPRIGHT, PICTURE, PICTURE, BASE, 3 * TILE, 0,
                0, null, false);
        assertEquals(2, coarser.sampleSize);
        for (long key : coarser.keys) {
            assertEquals(2, Tiles.sampleSizeOf(key));
        }
        assertTrue(coarser.pixels <= 3 * TILE);
    }

    /**
     * Moving right, the tiles to the right come before the ring behind, and on a tight budget
     * the ones behind are the ones left out.
     */
    @Test
    public void aMovingViewLooksAheadTheWayItMoves() {
        Viewport viewport = viewport(2548, 2548, 1f, false);
        TilePlan plan = TilePlan.plan(viewport, UPRIGHT, PICTURE, PICTURE, BASE, PLENTY, 1000, 0,
                null, false);

        long ahead = Tiles.key(1, 7, 4);
        long behind = Tiles.key(1, 3, 4);
        assertTrue(plan.wants(ahead));
        assertTrue(plan.wants(behind));
        assertTrue(plan.orderOf(ahead) < plan.orderOf(behind));
        // The first tile fetched ahead is on the screen's row, a screen to the right.
        assertEquals(TilePlan.AHEAD, plan.priorityOf(plan.keys.get(4)));
        assertTrue(Tiles.columnOf(plan.keys.get(4)) >= 6);

        TilePlan tight = TilePlan.plan(viewport, UPRIGHT, PICTURE, PICTURE, BASE, 8 * TILE, 1000,
                0, null, false);
        assertTrue(tight.wants(ahead));
        assertFalse(tight.wants(behind));

        // However fast it moves, it looks no more than a screen ahead.
        TilePlan fast = TilePlan.plan(viewport, UPRIGHT, PICTURE, PICTURE, BASE, PLENTY, 100_000,
                0, null, false);
        for (long key : fast.keys) {
            assertTrue(Tiles.columnOf(key) <= 7);
        }
    }

    /** While a zoom moves, the next coarser level under the screen comes before the ring. */
    @Test
    public void aZoomKeepsTheCoarserLevelUnderTheScreen() {
        Viewport viewport = viewport(2548, 2548, 1f, false);
        TilePlan plan = TilePlan.plan(viewport, UPRIGHT, PICTURE, PICTURE, BASE, PLENTY, 0, 0,
                null, true);

        // 2048 to 3048 at half detail is tiles 2 (1024 stored pixels each): just one.
        long coarser = Tiles.key(2, 2, 2);
        assertEquals(TilePlan.COARSER, plan.priorityOf(coarser));
        assertEquals(4, plan.orderOf(coarser));
        assertEquals(TilePlan.AHEAD, plan.priorityOf(plan.keys.get(5)));

        // Still, there is none.
        TilePlan still = TilePlan.plan(viewport, UPRIGHT, PICTURE, PICTURE, BASE, PLENTY, 0, 0,
                null, false);
        assertFalse(still.wants(coarser));
    }

    /** A zoom's landing comes first: the levels it passes through show only for a moment. */
    @Test
    public void aZoomFetchesWhereItLandsFirst() {
        Viewport viewport = viewport(2548, 2548, 1f, false);
        Viewport landing = viewport.copy();
        landing.scaleTo(0.5f, VIEW / 2f, VIEW / 2f);
        TilePlan plan = TilePlan.plan(viewport, UPRIGHT, PICTURE, PICTURE, BASE, PLENTY, 0, 0,
                landing, true);

        assertEquals(1, plan.sampleSize);
        long first = plan.keys.get(0);
        assertEquals(2, Tiles.sampleSizeOf(first));
        assertTrue(plan.isOnScreen(first));
        // The screen as it is still comes, after.
        for (long key : keys(1, 4, 5, 4, 5)) {
            assertTrue(plan.isOnScreen(key));
            assertTrue(plan.orderOf(key) > plan.orderOf(first));
        }
    }

    /** Zoomed out to where the low-resolution copy is detail enough, nothing is wanted. */
    @Test
    public void theLowResolutionCopyNeedsNoTiles() {
        Viewport viewport = viewport(PICTURE / 2, PICTURE / 2, (float) VIEW / PICTURE, false);
        TilePlan plan = TilePlan.plan(viewport, UPRIGHT, PICTURE, PICTURE, 8, PLENTY, 0, 0, null,
                true);
        assertEquals(0, plan.sampleSize);
        assertTrue(plan.keys.isEmpty());
        assertEquals(0, plan.pixels);
    }

    /** A panorama that wraps has a ring that runs off its right end on round its left. */
    @Test
    public void aWrappingRingRunsRoundTheEnd() {
        Orientation strip = Orientation.of(ExifInterface.ORIENTATION_NORMAL, PICTURE, 1000);
        Viewport viewport = new Viewport();
        viewport.setViewSize(VIEW, VIEW);
        viewport.setImage(PICTURE, 1000, true);
        // The window's right edge is the picture's: 7192 to 8192.
        viewport.reset(1f, PICTURE - VIEW / 2f, 500);
        TilePlan plan = TilePlan.plan(viewport, strip, PICTURE, 1000, BASE, PLENTY, 0, 0, null,
                false);

        assertTrue(plan.isOnScreen(Tiles.key(1, 15, 0)));
        assertEquals(TilePlan.AHEAD, plan.priorityOf(Tiles.key(1, 0, 0)));
        assertEquals(TilePlan.AHEAD, plan.priorityOf(Tiles.key(1, 13, 0)));
        assertFalse(plan.wants(Tiles.key(1, 1, 0)));
    }

    /** A picture its Exif turns is planned in its stored pixels, as the tiles are decoded. */
    @Test
    public void aTurnedPictureIsPlannedInStoredPixels() {
        // Stored 8192 x 4096, upright 4096 x 8192.
        Orientation turned = Orientation.of(ExifInterface.ORIENTATION_ROTATE_90, PICTURE, 4096);
        Viewport viewport = new Viewport();
        viewport.setViewSize(VIEW, VIEW);
        viewport.setImage(4096, PICTURE, false);
        viewport.reset(1f, 2548, 2548);
        TilePlan plan = TilePlan.plan(viewport, turned, PICTURE, 4096, BASE, PLENTY, 0, 0, null,
                false);

        Set<Long> expected = new LinkedHashSet<>();
        double[] stored = turned.toStored(2048, 2048, 3048, 3048);
        Tiles.covering(stored[0], stored[1], stored[2], stored[3], 1, PICTURE, 4096, expected);
        for (int i = 0; i < expected.size(); i++) {
            assertTrue(expected.contains(plan.keys.get(i)));
        }
    }

    /** A viewport on the square picture at a scale, centred on a picture pixel. */
    private static Viewport viewport(float centerX, float centerY, float scale, boolean wraps) {
        Viewport viewport = new Viewport();
        viewport.setViewSize(VIEW, VIEW);
        viewport.setImage(PICTURE, PICTURE, wraps);
        // Zoomable all the way out to the whole picture, as the viewer opens it.
        viewport.reset((float) VIEW / PICTURE, PICTURE / 2f, PICTURE / 2f);
        viewport.scaleTo(scale, VIEW / 2f, VIEW / 2f);
        viewport.moveTo(VIEW / 2f - centerX * scale, VIEW / 2f - centerY * scale);
        return viewport;
    }

    /** The keys of a block of tiles at a sample size, columns and rows inclusive. */
    private static Set<Long> keys(int sampleSize, int firstColumn, int lastColumn, int firstRow,
            int lastRow) {
        Set<Long> keys = new LinkedHashSet<>();
        for (int row = firstRow; row <= lastRow; row++) {
            for (int column = firstColumn; column <= lastColumn; column++) {
                keys.add(Tiles.key(sampleSize, column, row));
            }
        }
        return keys;
    }
}
