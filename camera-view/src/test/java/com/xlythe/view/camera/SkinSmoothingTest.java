package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Random;

/**
 * Face retouch's smoothing: skin inside a face's ellipse loses its small variations, while what
 * is outside the face, what is not skin, and a strong edge such as an eye are kept.
 */
public class SkinSmoothingTest {
    /** A light skin tone, which every skin test should take for skin. */
    private static final int SKIN = 0xFFD9A585;

    /** A sky blue, which is no skin. */
    private static final int SKY = 0xFF4A90D9;

    private static int[] noisyFill(int colour, int count, float sigma, long seed) {
        Random random = new Random(seed);
        int[] out = new int[count];
        for (int i = 0; i < count; i++) {
            int n = Math.round((float) random.nextGaussian() * sigma);
            int r = clamp(((colour >> 16) & 0xFF) + n);
            int g = clamp(((colour >> 8) & 0xFF) + n);
            int b = clamp((colour & 0xFF) + n);
            out[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        return out;
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }

    /** The spread of the red channel over a square. */
    private static double spread(int[] argb, int width, int left, int top, int side) {
        double sum = 0;
        double squares = 0;
        int n = 0;
        for (int y = top; y < top + side; y++) {
            for (int x = left; x < left + side; x++) {
                int r = (argb[y * width + x] >> 16) & 0xFF;
                sum += r;
                squares += r * r;
                n++;
            }
        }
        double mean = sum / n;
        return Math.sqrt(squares / n - mean * mean);
    }

    @Test
    public void skinIsSkinAndSkyIsNot() {
        assertEquals(1f, SkinSmoothing.skinWeight(SKIN), 0f);
        assertEquals(1f, SkinSmoothing.skinWeight(0xFF8D5524), 0f);
        assertEquals(0f, SkinSmoothing.skinWeight(SKY), 0f);
        assertEquals(0f, SkinSmoothing.skinWeight(0xFF20C040), 0f);
    }

    @Test
    public void theEllipseFadesAtItsRim() {
        assertEquals(1f, SkinSmoothing.ellipseWeight(0f), 0f);
        assertEquals(1f, SkinSmoothing.ellipseWeight(0.5f), 0f);
        assertEquals(0f, SkinSmoothing.ellipseWeight(1f), 0f);
        float rim = SkinSmoothing.ellipseWeight(0.8f);
        assertTrue(rim > 0f && rim < 1f);
    }

    /** The guided filter flattens small variations and keeps a hard edge. */
    @Test
    public void theFilterFlattensNoiseAndKeepsEdges() {
        int width = 40;
        float[] values = new float[width * width];
        Random random = new Random(1);
        for (int y = 0; y < width; y++) {
            for (int x = 0; x < width; x++) {
                values[y * width + x] = (x < 20 ? 60 : 200) + (float) random.nextGaussian() * 5;
            }
        }
        float[] out = SkinSmoothing.guidedFilter(values, width, width, 3, 100f);
        float edge = out[20 * width + 22] - out[20 * width + 17];
        assertTrue("the edge is kept: " + edge, edge > 120);
        double before = 0;
        double after = 0;
        for (int y = 5; y < 35; y++) {
            for (int x = 3; x < 14; x++) {
                before += Math.abs(values[y * width + x] - 60);
                after += Math.abs(out[y * width + x] - 60);
            }
        }
        assertTrue("the noise is flattened", after < before / 2);
    }

    /** Inside the face, skin's grain is smoothed; outside it, nothing changes. */
    @Test
    public void skinInsideTheFaceIsSmoothedAndNothingElse() {
        int width = 200;
        int height = 200;
        int[] argb = noisyFill(SKIN, width * height, 8, 2);
        int[] original = argb.clone();
        SkinSmoothing.Face face = new SkinSmoothing.Face(100, 80, 40, 0);
        SkinSmoothing.smooth(argb, width, height, 0, 0, face);

        float[] centre = face.centre();
        int cx = Math.round(centre[0]);
        int cy = Math.round(centre[1]);
        double before = spread(original, width, cx - 10, cy - 10, 20);
        double after = spread(argb, width, cx - 10, cy - 10, 20);
        assertTrue("smoothed from " + before + " to " + after, after < before * 0.6);
        assertEquals("outside the face", original[5 * width + 5], argb[5 * width + 5]);
        assertEquals(original[195 * width + 195], argb[195 * width + 195]);
    }

    @Test
    public void whatIsNotSkinIsKept() {
        int width = 120;
        int[] argb = noisyFill(SKY, width * width, 8, 3);
        int[] original = argb.clone();
        SkinSmoothing.smooth(argb, width, width, 0, 0, new SkinSmoothing.Face(60, 50, 30, 0));
        assertArrayEquals(original, argb);
    }

    /** A region of the picture is worked on in the picture's own coordinates. */
    @Test
    public void aRegionIsPlacedInThePicture() {
        int[] argb = noisyFill(SKIN, 50 * 50, 8, 4);
        int[] original = argb.clone();
        // The face is far from this region, which sits at (1000, 1000) in the picture.
        SkinSmoothing.smooth(argb, 50, 50, 1000, 1000, new SkinSmoothing.Face(100, 100, 20, 0));
        assertArrayEquals(original, argb);
    }

    /** A face lying on its side has its ellipse lying the same way. */
    @Test
    public void aSidewaysFaceHasASidewaysEllipse() {
        SkinSmoothing.Face upright = new SkinSmoothing.Face(100, 100, 40, 0);
        SkinSmoothing.Face chinLeft = new SkinSmoothing.Face(100, 100, 40, 90);
        assertTrue(upright.radii()[1] > upright.radii()[0]);
        assertTrue(chinLeft.radii()[0] > chinLeft.radii()[1]);
        assertTrue("below the eyes", upright.centre()[1] > 100);
        assertTrue("left of the eyes", chinLeft.centre()[0] < 100);
        assertTrue(new SkinSmoothing.Face(100, 100, 40, 270).centre()[0] > 100);
        assertTrue(new SkinSmoothing.Face(100, 100, 40, 180).centre()[1] < 100);
    }
}
