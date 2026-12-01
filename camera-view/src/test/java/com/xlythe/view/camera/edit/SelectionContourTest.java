package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

/**
 * Tracing the outlines of a selection's mask: where they run, which way round, which are kept,
 * and how one is turned to match a loop.
 */
public class SelectionContourTest {
    /** Points per outline in these tests. */
    private static final int POINTS = 128;

    @Test
    public void aDiscIsOutlinedAlongItsEdgeClockwise() {
        byte[] mask = new byte[120 * 100];
        disc(mask, 120, 60, 50, 30);

        List<float[]> outlines = SelectionContour.trace(mask, 120, 100, POINTS, 0.02f, 6);

        assertEquals(1, outlines.size());
        float[] outline = outlines.get(0);
        assertEquals(POINTS * 2, outline.length);
        for (int i = 0; i < POINTS; i++) {
            double r = Math.hypot(outline[i * 2] - 60, outline[i * 2 + 1] - 50);
            assertEquals("point " + i + " lies on the edge", 30, r, 1.2);
        }
        assertTrue("clockwise on screen", SelectionContour.signedArea(outline, POINTS) > 0);
    }

    @Test
    public void theOutlinesPointsAreEvenlySpaced() {
        byte[] mask = new byte[120 * 100];
        rect(mask, 120, 20, 30, 100, 70);

        float[] outline = SelectionContour.trace(mask, 120, 100, POINTS, 0.02f, 6).get(0);

        double perimeter = 2 * (80 + 40);
        for (int i = 0; i < POINTS; i++) {
            int j = (i + 1) % POINTS;
            double step = Math.hypot(outline[j * 2] - outline[i * 2],
                    outline[j * 2 + 1] - outline[i * 2 + 1]);
            assertEquals("step " + i, perimeter / POINTS, step, 0.8);
        }
    }

    @Test
    public void separateObjectsAreOutlinedSeparatelyBiggestFirst() {
        byte[] mask = new byte[200 * 100];
        disc(mask, 200, 50, 50, 20);
        disc(mask, 200, 140, 50, 35);

        List<float[]> outlines = SelectionContour.trace(mask, 200, 100, POINTS, 0.02f, 6);

        assertEquals(2, outlines.size());
        assertCentredOn(outlines.get(0), 140, 50);
        assertCentredOn(outlines.get(1), 50, 50);
    }

    @Test
    public void aHoleIsLeftToTheMask() {
        byte[] mask = new byte[120 * 120];
        disc(mask, 120, 60, 60, 40);
        // Clears the middle again, as the gap in a cup's handle would be.
        byte[] hole = new byte[120 * 120];
        disc(hole, 120, 60, 60, 15);
        for (int i = 0; i < mask.length; i++) {
            if (hole[i] != 0) {
                mask[i] = 0;
            }
        }

        List<float[]> outlines = SelectionContour.trace(mask, 120, 120, POINTS, 0.02f, 6);

        assertEquals("only the outside", 1, outlines.size());
        float[] outline = outlines.get(0);
        for (int i = 0; i < POINTS; i++) {
            assertEquals(40, Math.hypot(outline[i * 2] - 60, outline[i * 2 + 1] - 60), 1.2);
        }
    }

    @Test
    public void specksAndOutlinesBeyondTheLimitAreDropped() {
        byte[] mask = new byte[300 * 100];
        disc(mask, 300, 50, 50, 40);
        disc(mask, 300, 150, 50, 20);
        // A speck of 2 by 2, far below 2% of the biggest.
        rect(mask, 300, 250, 50, 252, 52);

        assertEquals(2, SelectionContour.trace(mask, 300, 100, POINTS, 0.02f, 6).size());
        assertEquals(1, SelectionContour.trace(mask, 300, 100, POINTS, 0.02f, 1).size());
    }

    @Test
    public void aSoftEdgeIsOutlinedWhereItIsHalfOpaque() {
        byte[] mask = new byte[100 * 20];
        // Opacity rises across x from 0 at 30 to 255 at 70, and stays.
        for (int y = 5; y < 15; y++) {
            for (int x = 0; x < 100; x++) {
                int a = Math.max(0, Math.min(255, (x - 30) * 255 / 40));
                mask[y * 100 + x] = (byte) (x < 95 ? a : 0);
            }
        }

        float[] outline = SelectionContour.trace(mask, 100, 20, POINTS, 0.02f, 6).get(0);

        float left = Float.MAX_VALUE;
        for (int i = 0; i < POINTS; i++) {
            left = Math.min(left, outline[i * 2]);
        }
        assertEquals("the left edge is at half opacity", 50, left, 1.5);
    }

    @Test
    public void aLargeMaskIsTracedOnACoarserGridButStillOnTheEdge() {
        int width = 4000;
        int height = 3000;
        byte[] mask = new byte[width * height];
        rect(mask, width, 1000, 800, 3000, 2200);

        long start = System.nanoTime();
        float[] outline = SelectionContour.trace(mask, width, height, POINTS, 0.02f, 6).get(0);
        long millis = (System.nanoTime() - start) / 1_000_000;

        int block = SelectionContour.block(width, height);
        assertEquals("16 pixels a cell", 16, block);
        for (int i = 0; i < POINTS; i++) {
            float x = outline[i * 2];
            float y = outline[i * 2 + 1];
            double fromEdge = Math.min(Math.min(Math.abs(x - 1000), Math.abs(x - 3000)),
                    Math.min(Math.abs(y - 800), Math.abs(y - 2200)));
            assertTrue("point " + i + " (" + x + ", " + y + ") is near the edge",
                    fromEdge <= block * 2);
        }
        assertTrue("traced in " + millis + " ms", millis < 2000);
    }

    @Test
    public void anObjectCutOffByThePictureIsNotOutlinedAlongTheCut() {
        byte[] mask = new byte[100 * 50];
        rect(mask, 100, 0, 0, 50, 50);

        float[] outline = SelectionContour.trace(mask, 100, 50, POINTS, 0.02f, 6).get(0);
        float[] visible = SelectionContour.visibility(outline, 100, 50);

        int shown = 0;
        for (int i = 0; i < POINTS; i++) {
            float x = outline[i * 2];
            assertTrue("inside the picture", x >= 0 && x <= 100);
            if (visible[i] > 0) {
                shown++;
                assertEquals("only the object's own edge is drawn", 50, x, 1.5);
            }
        }
        assertTrue("its own edge is drawn: " + shown, shown > POINTS / 6);
    }

    @Test
    public void anEmptyMaskHasNoOutlines() {
        assertTrue(SelectionContour.trace(new byte[40 * 40], 40, 40, POINTS, 0.02f, 6)
                .isEmpty());
    }

    @Test
    public void diagonalCornersJoinOnlyWhereTheMiddleIsInside() {
        // Two opaque cells touching at a corner: whether they are one outline or two depends on
        // the middle of the cell between them.
        float[] apart = grid(new float[][] {
                {0, 0, 0, 0},
                {0, 255, 0, 0},
                {0, 0, 255, 0},
                {0, 0, 0, 0}});
        assertEquals(2, SelectionContour.march(apart, 4, 4).size());

        // The other two corners are outside, but bright enough to lift the middle over half.
        float[] joined = grid(new float[][] {
                {0, 0, 0, 0},
                {0, 255, 30, 0},
                {0, 30, 255, 0},
                {0, 0, 0, 0}});
        assertEquals(1, SelectionContour.march(joined, 4, 4).size());
    }

    @Test
    public void anOutlineIsTurnedToMatchALoop() {
        // A loop round a circle, drawn the other way round and starting a third of the way on.
        int count = 64;
        float[] loop = new float[count * 2];
        float[] outline = new float[count * 2];
        for (int i = 0; i < count; i++) {
            double a = 2 * Math.PI * i / count;
            loop[i * 2] = (float) (100 + 80 * Math.cos(a));
            loop[i * 2 + 1] = (float) (100 + 80 * Math.sin(a));
            double b = -2 * Math.PI * (i + count / 3) / count;
            outline[i * 2] = (float) (100 + 40 * Math.cos(b));
            outline[i * 2 + 1] = (float) (100 + 40 * Math.sin(b));
        }

        float[] turned = SelectionContour.alignTo(loop, outline);

        assertEquals("the loop's way round",
                SelectionContour.signedArea(loop, count) > 0,
                SelectionContour.signedArea(turned, count) > 0);
        for (int i = 0; i < count; i++) {
            double loopAngle = Math.atan2(loop[i * 2 + 1] - 100, loop[i * 2] - 100);
            double turnedAngle = Math.atan2(turned[i * 2 + 1] - 100, turned[i * 2] - 100);
            double apart = Math.abs(Math.atan2(Math.sin(loopAngle - turnedAngle),
                    Math.cos(loopAngle - turnedAngle)));
            assertTrue("point " + i + " is beside its loop point", apart < 0.1);
        }
    }

    @Test
    public void resamplingAnOpenLineKeepsItsEnds() {
        float[] line = {0, 0, 10, 0, 10, 30};

        float[] even = SelectionContour.resample(line, 3, false, 5);

        assertEquals(0, even[0], 1e-4);
        assertEquals(0, even[1], 1e-4);
        assertEquals(10, even[8], 1e-4);
        assertEquals(30, even[9], 1e-4);
        assertEquals("a quarter of the way along", 10, even[2], 1e-4);
        assertEquals(0, even[3], 1e-4);
    }

    private static void assertCentredOn(float[] outline, float x, float y) {
        float sumX = 0;
        float sumY = 0;
        int count = outline.length / 2;
        for (int i = 0; i < count; i++) {
            sumX += outline[i * 2];
            sumY += outline[i * 2 + 1];
        }
        assertEquals(x, sumX / count, 1.5);
        assertEquals(y, sumY / count, 1.5);
    }

    /** Fills a disc, with an edge softened over a pixel as a model's mask is. */
    private static void disc(byte[] mask, int width, float cx, float cy, float radius) {
        int height = mask.length / width;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double d = Math.hypot(x + 0.5 - cx, y + 0.5 - cy);
                double coverage = Math.max(0, Math.min(1, radius - d + 0.5));
                int a = (int) Math.round(255 * coverage);
                if (a > (mask[y * width + x] & 0xFF)) {
                    mask[y * width + x] = (byte) a;
                }
            }
        }
    }

    private static void rect(byte[] mask, int width, int left, int top, int right, int bottom) {
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                mask[y * width + x] = (byte) 255;
            }
        }
    }

    /** A grid of node values, row by row. */
    private static float[] grid(float[][] rows) {
        int width = rows[0].length;
        float[] values = new float[rows.length * width];
        for (int y = 0; y < rows.length; y++) {
            System.arraycopy(rows[y], 0, values, y * width, width);
        }
        return values;
    }
}
