package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Random;

/**
 * Lining a burst's frames up and averaging them: a shift is found where the hand moved the
 * frame, the average has less noise than any one frame, and something that moved in one frame
 * is left to the reference rather than smeared in.
 */
public class StackedFramesTest {
    /** Detail to line up on: a pattern of blobs, the same for every test. */
    private static int[] scene(int width, int height, long seed) {
        Random random = new Random(seed);
        float[][] blobs = new float[40][];
        for (int i = 0; i < blobs.length; i++) {
            blobs[i] = new float[] {random.nextFloat() * width, random.nextFloat() * height,
                    4 + random.nextFloat() * 12, 60 + random.nextFloat() * 160};
        }
        int[] argb = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                float value = 40;
                for (float[] blob : blobs) {
                    float dx = x - blob[0];
                    float dy = y - blob[1];
                    value += blob[3] * (float) Math.exp(-(dx * dx + dy * dy)
                            / (2 * blob[2] * blob[2]));
                }
                int v = Math.min(255, Math.round(value));
                argb[y * width + x] = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
        }
        return argb;
    }

    /** A window of a larger picture, starting at (left, top). */
    private static int[] window(int[] argb, int width, int left, int top, int w, int h) {
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            System.arraycopy(argb, (top + y) * width + left, out, y * w, w);
        }
        return out;
    }

    /** Grey noise of a standard deviation added to every channel. */
    private static int[] noisy(int[] argb, float sigma, long seed) {
        Random random = new Random(seed);
        int[] out = new int[argb.length];
        for (int i = 0; i < argb.length; i++) {
            int v = argb[i] & 0xFF;
            int n = Math.max(0, Math.min(255, Math.round(v + (float) random.nextGaussian() * sigma)));
            out[i] = 0xFF000000 | (n << 16) | (n << 8) | n;
        }
        return out;
    }

    private static double rootMeanSquare(int[] a, int[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) {
            double d = (a[i] & 0xFF) - (b[i] & 0xFF);
            sum += d * d;
        }
        return Math.sqrt(sum / a.length);
    }

    @Test
    public void lumaWeighsGreenMost() {
        assertEquals(255, StackedFrames.luma(0xFFFFFFFF));
        assertEquals(0, StackedFrames.luma(0xFF000000));
        assertTrue(StackedFrames.luma(0xFF00FF00) > StackedFrames.luma(0xFFFF0000));
        assertTrue(StackedFrames.luma(0xFFFF0000) > StackedFrames.luma(0xFF0000FF));
    }

    @Test
    public void halvingAveragesEachSquare() {
        StackedFrames.Luma luma = new StackedFrames.Luma(4, 2,
                new int[] {0, 4, 8, 8, 4, 0, 8, 8});
        StackedFrames.Luma half = StackedFrames.half(luma);
        assertEquals(2, half.width);
        assertEquals(1, half.height);
        assertArrayEquals(new int[] {2, 8}, half.values);
    }

    /** A shaken frame is softer, and the sharpest frame is the reference. */
    @Test
    public void theSharpestFrameIsChosen() {
        int[] sharp = new int[64 * 64];
        for (int i = 0; i < sharp.length; i++) {
            // Stripes two pixels wide, which any shake smears.
            int v = ((i % 64) / 2) % 2 == 0 ? 40 : 200;
            sharp[i] = 0xFF000000 | (v << 16) | (v << 8) | v;
        }
        StackedFrames.Luma crisp = StackedFrames.luma(sharp, 64, 64);
        int[] smeared = new int[sharp.length];
        for (int i = 0; i < sharp.length; i++) {
            int x = i % 64;
            int left = sharp[i - (x > 0 ? 1 : 0)] & 0xFF;
            int right = sharp[i + (x < 63 ? 1 : 0)] & 0xFF;
            int v = (left + 2 * (sharp[i] & 0xFF) + right) / 4;
            smeared[i] = 0xFF000000 | (v << 16) | (v << 8) | v;
        }
        StackedFrames.Luma soft = StackedFrames.luma(smeared, 64, 64);
        assertTrue(StackedFrames.sharpness(crisp) > StackedFrames.sharpness(soft));
        assertEquals(1, StackedFrames.sharpest(new StackedFrames.Luma[] {soft, crisp}));
    }

    /** Where the hand moved the frame, the shift brings it back over the reference. */
    @Test
    public void aShiftedFrameIsFound() {
        int[] big = scene(400, 300, 2);
        int[] reference = window(big, 400, 40, 30, 320, 240);
        int[] moved = window(big, 400, 40 + 13, 30 - 9, 320, 240);
        int[] shift = StackedFrames.shift(StackedFrames.luma(reference, 320, 240),
                StackedFrames.luma(moved, 320, 240), StackedFrames.MAX_SHIFT);
        // The moved window starts 13 right and 9 up, so the reference's (x, y) is at
        // (x - 13, y + 9) in it.
        assertArrayEquals(new int[] {-13, 9}, shift);
    }

    @Test
    public void aStillFrameStaysWhereItIs() {
        int[] reference = scene(160, 120, 3);
        StackedFrames.Luma luma = StackedFrames.luma(reference, 160, 120);
        assertArrayEquals(new int[] {0, 0}, StackedFrames.shift(luma, luma, 8));
    }

    @Test
    public void aFlatSceneStaysWhereItIs() {
        int[] flat = new int[100 * 80];
        java.util.Arrays.fill(flat, 0xFF808080);
        StackedFrames.Luma luma = StackedFrames.luma(flat, 100, 80);
        assertArrayEquals(new int[] {0, 0}, StackedFrames.shift(luma, luma, 8));
    }

    /** Averaging six noisy frames cuts the noise by about the square root of six. */
    @Test
    public void theAverageHasLessNoise() {
        int width = 96;
        int height = 64;
        // Kept between black and white, so the noise is never clipped one way.
        int[] clean = scene(width, height, 4);
        for (int i = 0; i < clean.length; i++) {
            int v = 60 + (clean[i] & 0xFF) / 2;
            clean[i] = 0xFF000000 | (v << 16) | (v << 8) | v;
        }
        int[] reference = noisy(clean, 6, 10);
        StackedFrames.Accumulator average = new StackedFrames.Accumulator(reference, width, height);
        for (int i = 1; i < 6; i++) {
            average.add(noisy(clean, 6, 10 + i), null);
        }
        double before = rootMeanSquare(reference, clean);
        double after = rootMeanSquare(average.average(), clean);
        assertTrue("noise went from " + before + " to " + after, after < before / 1.8);
    }

    /** Something that moves in one frame is left to the reference there. */
    @Test
    public void somethingThatMovedIsNotSmearedIn() {
        int width = 64;
        int height = 64;
        int[] reference = new int[width * height];
        java.util.Arrays.fill(reference, 0xFF404040);
        int[] passerBy = reference.clone();
        for (int y = 20; y < 40; y++) {
            for (int x = 20; x < 40; x++) {
                passerBy[y * width + x] = 0xFFF0F0F0;
            }
        }
        StackedFrames.Accumulator average = new StackedFrames.Accumulator(reference, width, height);
        average.add(passerBy, null);
        int[] out = average.average();
        assertEquals("the middle of what moved", 0x40, out[30 * width + 30] & 0xFF);
        assertEquals("the scene around it", 0x40, out[5 * width + 5] & 0xFF);
    }

    /** A pixel a frame has nothing for, along the edge it moved away from, is the reference's. */
    @Test
    public void pixelsAFrameLacksAreTheReferences() {
        int[] reference = new int[] {0xFF101010, 0xFF101010, 0xFF101010, 0xFF101010};
        int[] frame = new int[] {0xFF121212, 0xFFFFFFFF, 0xFF121212, 0xFFFFFFFF};
        boolean[] valid = {true, false, true, false};
        StackedFrames.Accumulator average = new StackedFrames.Accumulator(reference, 2, 2);
        average.add(frame, valid);
        int[] out = average.average();
        assertEquals(0x10, out[1] & 0xFF);
        assertEquals(0x11, out[0] & 0xFF);
    }

    @Test
    public void weightsFallOffWithDifference() {
        assertEquals(StackedFrames.FULL_WEIGHT, StackedFrames.weight(100, 100 + StackedFrames.AGREE));
        assertEquals(0, StackedFrames.weight(100, 100 + StackedFrames.DISAGREE));
        int between = StackedFrames.weight(100, 100 + (StackedFrames.AGREE + StackedFrames.DISAGREE) / 2);
        assertTrue(between > 0 && between < StackedFrames.FULL_WEIGHT);
    }

    /** The refine region sits on detail, inside the picture. */
    @Test
    public void theRefineRegionIsOnDetailAndInside() {
        int[] argb = new int[200 * 100];
        java.util.Arrays.fill(argb, 0xFF808080);
        int[] detail = scene(50, 50, 5);
        for (int y = 0; y < 50; y++) {
            System.arraycopy(detail, y * 50, argb, (40 + y) * 200 + 140, 50);
        }
        int[] region = StackedFrames.refineRegion(StackedFrames.luma(argb, 200, 100), 10f, 2000,
                1000);
        assertEquals(StackedFrames.REFINE_SIDE, region[2]);
        assertTrue("on the right, where the detail is: " + region[0], region[0] >= 1000);
        assertTrue(region[0] + region[2] <= 2000);
        assertTrue(region[1] >= 0 && region[1] + region[3] <= 1000);
    }

    @Test
    public void framesOfDifferentSizesAreNotLinedUp() {
        StackedFrames.Luma a = new StackedFrames.Luma(2, 2, new int[4]);
        StackedFrames.Luma b = new StackedFrames.Luma(2, 3, new int[6]);
        try {
            StackedFrames.shift(a, b, 4);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("expected an IllegalArgumentException");
    }
}
