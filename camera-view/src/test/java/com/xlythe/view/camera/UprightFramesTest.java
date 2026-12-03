package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.FakeImage;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * A camera frame becomes an upright bitmap: each pixel's colour from its own luma and the chroma
 * of its two-by-two block, whatever the planes' strides, turned the way the frame says and
 * thinned out to fit a bound.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class UprightFramesTest {
    private static final int WIDTH = 8;
    private static final int HEIGHT = 6;

    @Test
    public void anUprightFrameKeepsEveryPixelWhereItWas() {
        for (int stride : new int[] {1, 2}) {
            Bitmap bitmap = UprightFrames.toBitmap(FakeImage.yuv420(WIDTH, HEIGHT, 4, stride),
                    0, 0);

            assertEquals(WIDTH, bitmap.getWidth());
            assertEquals(HEIGHT, bitmap.getHeight());
            for (int row = 0; row < HEIGHT; row++) {
                for (int col = 0; col < WIDTH; col++) {
                    assertColor("stride " + stride + " at " + col + "," + row,
                            expected(row, col), bitmap.getPixel(col, row));
                }
            }
        }
    }

    @Test
    public void aQuarterTurnPutsTheFirstRowDownTheRightEdge() {
        Bitmap bitmap = UprightFrames.toBitmap(FakeImage.yuv420(WIDTH, HEIGHT, 0, 2), 90, 0);

        assertEquals(HEIGHT, bitmap.getWidth());
        assertEquals(WIDTH, bitmap.getHeight());
        for (int row = 0; row < HEIGHT; row++) {
            for (int col = 0; col < WIDTH; col++) {
                assertColor(col + "," + row, expected(row, col),
                        bitmap.getPixel(HEIGHT - 1 - row, col));
            }
        }
    }

    @Test
    public void aHalfTurnTurnsTheFrameUpsideDown() {
        Bitmap bitmap = UprightFrames.toBitmap(FakeImage.yuv420(WIDTH, HEIGHT, 0, 1), 180, 0);

        assertColor("the first pixel is last", expected(0, 0),
                bitmap.getPixel(WIDTH - 1, HEIGHT - 1));
        assertColor(expected(HEIGHT - 1, 2), bitmap.getPixel(WIDTH - 3, 0));
    }

    @Test
    public void threeQuarterTurnsPutTheFirstRowDownTheLeftEdge() {
        Bitmap bitmap = UprightFrames.toBitmap(FakeImage.yuv420(WIDTH, HEIGHT, 0, 1), 270, 0);

        assertEquals(HEIGHT, bitmap.getWidth());
        for (int col = 0; col < WIDTH; col++) {
            assertColor(expected(0, col), bitmap.getPixel(0, WIDTH - 1 - col));
        }
    }

    @Test
    public void aBoundThinsTheFrameOutByAWholeStep() {
        Bitmap bitmap = UprightFrames.toBitmap(FakeImage.yuv420(WIDTH, HEIGHT, 0, 2), 0, 4);

        assertEquals(WIDTH / 2, bitmap.getWidth());
        assertEquals(HEIGHT / 2, bitmap.getHeight());
        assertColor("every other pixel", expected(2, 4), bitmap.getPixel(2, 1));
    }

    @Test
    public void theStepIsTheSmallestThatFits() {
        assertEquals(1, UprightFrames.step(640, 480, 640));
        assertEquals(2, UprightFrames.step(641, 480, 640));
        assertEquals(3, UprightFrames.step(1920, 1080, 640));
        assertEquals("no bound", 1, UprightFrames.step(4000, 3000, 0));
    }

    @Test
    public void onlyYuvCanBeRead() {
        assertThrows(IllegalArgumentException.class, () -> UprightFrames.toBitmap(
                FakeImage.jpeg(4, 4, new byte[] {1}), 0, 0));
    }

    /** The colour a correct conversion gives the frame's pixel, by the BT.601 full range. */
    private static int expected(int row, int col) {
        int chromaWidth = WIDTH / 2;
        int index = (row / 2) * chromaWidth + col / 2;
        int y = FakeImage.expectedLuma(WIDTH, row, col) & 0xFF;
        int u = (FakeImage.expectedU(index) & 0xFF) - 128;
        int v = (FakeImage.expectedV(index) & 0xFF) - 128;
        return Color.rgb(clamp(y + 1.402 * v), clamp(y - 0.344136 * u - 0.714136 * v),
                clamp(y + 1.772 * u));
    }

    private static int clamp(double value) {
        return (int) Math.max(0, Math.min(255, Math.round(value)));
    }

    private static void assertColor(int expected, int actual) {
        assertColor("", expected, actual);
    }

    /** Each channel within two levels, which is the integer arithmetic's rounding. */
    private static void assertColor(String message, int expected, int actual) {
        String detail = message + ": expected #" + Integer.toHexString(expected) + " but was #"
                + Integer.toHexString(actual);
        assertEquals(detail, 0xFF, Color.alpha(actual));
        assertEquals(detail, Color.red(expected), Color.red(actual), 2);
        assertEquals(detail, Color.green(expected), Color.green(actual), 2);
        assertEquals(detail, Color.blue(expected), Color.blue(actual), 2);
    }
}
