package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.exifinterface.media.ExifInterface;

import org.junit.Test;

import java.util.Arrays;

/**
 * Background blur on a picture: the subject stays sharp where the mask says subject, the rest is
 * the blurred copy, and a mask of an upright picture lands on the stored picture however it is
 * turned.
 */
public class StillBlurTest {
    @Test
    public void theReducedCopyIsTheLibrarysLiveSize() {
        assertArrayEquals(new int[] {128, 96}, StillBlur.reducedSize(4000, 3000));
        assertArrayEquals(new int[] {96, 171}, StillBlur.reducedSize(1080, 1920));
        assertArrayEquals(new int[] {50, 40}, StillBlur.reducedSize(50, 40));
    }

    @Test
    public void theGaussianKeepsBrightness() {
        float[] weights = StillBlur.gaussian(StillBlur.BLUR_RADIUS, StillBlur.BLUR_RADIUS / 2f);
        float total = weights[0];
        for (int i = 1; i < weights.length; i++) {
            total += 2 * weights[i];
            assertTrue(weights[i] < weights[i - 1]);
        }
        assertEquals(1f, total, 1e-5);
    }

    @Test
    public void aFlatPictureBlursToItself() {
        int[] flat = new int[20 * 10];
        Arrays.fill(flat, 0xFF336699);
        assertArrayEquals(flat, StillBlur.blur(flat, 20, 10));
    }

    @Test
    public void blurringSpreadsAnEdge() {
        int[] edge = new int[20 * 4];
        for (int i = 0; i < edge.length; i++) {
            edge[i] = (i % 20) < 10 ? 0xFF000000 : 0xFFFFFFFF;
        }
        int[] out = StillBlur.blur(edge, 20, 4);
        int nearEdge = out[2 * 20 + 9] & 0xFF;
        assertTrue("the dark side picks up light: " + nearEdge, nearEdge > 40);
        assertEquals("far from it, nothing changes", 0, out[2 * 20] & 0xFF);
    }

    /** Where the mask says subject the picture is kept; elsewhere the blurred copy shows. */
    @Test
    public void theSubjectIsKeptAndTheBackgroundBlurred() {
        int width = 40;
        int height = 20;
        int[] picture = new int[width * height];
        Arrays.fill(picture, 0xFFFF0000);
        int[] blurred = new int[4 * 2];
        Arrays.fill(blurred, 0xFF0000FF);
        float[] confidence = new float[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width / 2; x++) {
                confidence[y * width + x] = 1f;
            }
        }
        StillBlur.Mask mask = new StillBlur.Mask(width, height, confidence,
                ExifInterface.ORIENTATION_NORMAL);
        StillBlur.composite(picture, width, 0, height, height, blurred, 4, 2, mask);
        assertEquals("the subject", 0xFFFF0000, picture[10 * width + 5]);
        assertEquals("the background", 0xFF0000FF, picture[10 * width + 35]);
    }

    /**
     * A mask made of the picture upright lands on the stored picture, which here is turned a
     * quarter: the upright picture's left half is the stored picture's top half.
     */
    @Test
    public void theMaskFollowsTheOrientation() {
        // Upright, 20 wide and 40 tall, with the subject on the left half.
        float[] confidence = new float[20 * 40];
        for (int y = 0; y < 40; y++) {
            for (int x = 0; x < 10; x++) {
                confidence[y * 20 + x] = 1f;
            }
        }
        StillBlur.Mask mask = new StillBlur.Mask(20, 40, confidence,
                ExifInterface.ORIENTATION_ROTATE_90);
        // Stored 40 wide and 20 tall; turned 90 clockwise to show, its bottom becomes the left.
        assertEquals(1f, mask.at(0.5f, 0.9f), 1e-3);
        assertEquals(0f, mask.at(0.5f, 0.1f), 1e-3);
    }

    @Test
    public void theEdgeIsSoft() {
        assertEquals(0f, StillBlur.smoothstep(0.25f, 0.75f, 0.1f), 0f);
        assertEquals(1f, StillBlur.smoothstep(0.25f, 0.75f, 0.9f), 0f);
        assertEquals(0.5f, StillBlur.smoothstep(0.25f, 0.75f, 0.5f), 1e-6);
    }
}
