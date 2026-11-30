package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Matrix;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** The proportions a rectangle seen at an angle really has, and the warp that squares it. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class PerspectiveTest {
    private static final int WIDTH = 4000;
    private static final int HEIGHT = 3000;
    /** A phone's usual lens, which is what is taken when the corners lean one way only. */
    private static final double FOCAL = Perspective.FOCAL_LENGTH * WIDTH;

    @Test
    public void aRectangleTiltedAwayKeepsItsTrueProportions() {
        // A 3:2 card, tilted back, then also sideways and turned, seen by one camera.
        double[][] poses = {{0.6, 0, 0}, {0.5, 0.3, 0.2}, {-0.4, 0.5, -0.3}, {0.7, -0.2, 0.1}};
        for (double[] pose : poses) {
            float[] corners = DocumentPictures.project(300, 200, 900, pose[0], pose[1], pose[2],
                    FOCAL, WIDTH, HEIGHT);
            assertTrue(Perspective.isValid(corners));
            double proportions = Perspective.proportions(
                    Perspective.toPixels(corners, WIDTH, HEIGHT), WIDTH, HEIGHT);
            assertEquals("pose " + pose[0] + "," + pose[1] + "," + pose[2], 1.5, proportions,
                    0.015);
        }
    }

    @Test
    public void leaningTwoWaysTheCornersFixTheLens() {
        // A camera with a long lens: the corners say so, so the proportions still come out.
        float[] corners = DocumentPictures.project(300, 200, 2400, 0.6, 0.4, 0.1, 9000, WIDTH,
                HEIGHT);
        assertEquals(1.5, Perspective.proportions(Perspective.toPixels(corners, WIDTH, HEIGHT),
                WIDTH, HEIGHT), 0.015);
    }

    @Test
    public void theSidesAloneWouldBeWrong() {
        // Tilted back by 50 degrees, a square's sides as seen are far from equal.
        float[] corners = DocumentPictures.project(200, 200, 700, 0.9, 0, 0, FOCAL, WIDTH,
                HEIGHT);
        float[] pixels = Perspective.toPixels(corners, WIDTH, HEIGHT);
        double across = Math.hypot(pixels[2] - pixels[0], pixels[3] - pixels[1]);
        double down = Math.hypot(pixels[6] - pixels[0], pixels[7] - pixels[1]);
        assertTrue("seen squashed: " + across / down, across / down > 1.3);
        assertEquals(1.0, Perspective.proportions(pixels, WIDTH, HEIGHT), 0.01);
    }

    @Test
    public void aShapeWithNoPerspectiveKeepsItsSides() {
        float[] flat = {100, 100, 700, 100, 700, 500, 100, 500};
        assertEquals(1.5, Perspective.proportions(flat, WIDTH, HEIGHT), 1e-6);
        float[] slanted = {100, 100, 700, 200, 700, 600, 100, 500};
        assertEquals(Math.hypot(600, 100) / 400, Perspective.proportions(slanted, WIDTH, HEIGHT),
                1e-6);
    }

    @Test
    public void aPageOrCardIsTakenAsOne() {
        assertEquals(210f / 297f, Perspective.knownOr(0.71), 1e-6);
        assertEquals(85.6f / 54f, Perspective.knownOr(1.57), 1e-6);
        assertEquals(1.2, Perspective.knownOr(1.2), 1e-9);
        float[] a4 = DocumentPictures.project(210, 297, 800, 0.5, 0.2, 0.1, FOCAL, WIDTH,
                HEIGHT);
        int[] size = Perspective.outputSize(Perspective.toPixels(a4, WIDTH, HEIGHT), WIDTH,
                HEIGHT);
        assertEquals(210f / 297f, size[0] / (float) size[1], 0.002f);
    }

    @Test
    public void theWarpPutsTheCornersOnTheRectangle() {
        float[] corners = {120, 80, 900, 140, 860, 700, 90, 640};
        Matrix matrix = Perspective.toRectangle(corners, 600, 400);
        float[] mapped = corners.clone();
        matrix.mapPoints(mapped);
        assertArrayEquals(new float[] {0, 0, 600, 0, 600, 400, 0, 400}, mapped, 0.05f);
    }

    @Test
    public void onlyAConvexClockwiseShapeIsAPerspective() {
        assertTrue(Perspective.isValid(Perspective.WHOLE));
        assertTrue(Perspective.isValid(new float[] {0.1f, 0.2f, 0.9f, 0.1f, 0.8f, 0.9f, 0.2f,
                0.8f}));
        assertFalse("anticlockwise", Perspective.isValid(new float[] {0, 0, 0, 1, 1, 1, 1, 0}));
        assertFalse("folded", Perspective.isValid(new float[] {0, 0, 1, 1, 1, 0, 0, 1}));
        assertFalse("dented", Perspective.isValid(new float[] {0, 0, 1, 0, 0.3f, 0.3f, 0, 1}));
        assertFalse("outside", Perspective.isValid(new float[] {0, 0, 1.2f, 0, 1, 1, 0, 1}));
        assertFalse("too few", Perspective.isValid(new float[] {0, 0, 1, 0, 1, 1}));
        assertFalse("a sliver", Perspective.isValid(new float[] {0, 0, 1, 0, 1, 0.00005f, 0,
                0.00005f}));
    }
}
