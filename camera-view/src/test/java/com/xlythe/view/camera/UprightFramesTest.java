package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.media.FakeImage;
import android.media.Image;

import com.xlythe.view.camera.stream.VideoRecorder;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.ByteBuffer;

/**
 * A camera frame becomes an upright bitmap: each pixel's colour from its own luma and the chroma
 * of its two-by-two block, whatever the planes' strides, turned the way the frame says and
 * thinned out to fit a bound. Or it is copied into NV21 at full size, turned the same way.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class UprightFramesTest {
    private static final int WIDTH = 8;
    private static final int HEIGHT = 6;
    /**
     * An NV21 frame four pixels wide and two high: luma 1 to 8 row by row, then one row of two V
     * and U pairs, (10, 11) on the left and (12, 13) on the right.
     */
    private static final byte[] FRAME = {
            1, 2, 3, 4,
            5, 6, 7, 8,
            10, 11, 12, 13};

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

    /**
     * A frame stream's frame without an image, as the old camera API's below API 23, reads the
     * same from its planes as one with.
     */
    @Test
    public void aFrameWithoutAnImageReadsAsOneWith() {
        FakeImage image = FakeImage.yuv420(WIDTH, HEIGHT, 4, 2);
        FrameStream stream = FrameStream.forLibrary(new VideoRecorder.Canvas() {
            @Override
            public void attachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {}

            @Override
            public void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {}
        }, new FrameStream.Params(), frame -> {});
        Image.Plane[] planes = image.getPlanes();
        FrameStream.Plane[] copied = new FrameStream.Plane[planes.length];
        for (int i = 0; i < planes.length; i++) {
            copied[i] = new FrameStream.Plane(planes[i].getBuffer(), planes[i].getRowStride(),
                    planes[i].getPixelStride());
        }
        FrameStream.Frame withImage = stream.new Frame(image, 90, false);
        FrameStream.Frame planesOnly = stream.new Frame(WIDTH, HEIGHT, ImageFormat.YUV_420_888,
                image.getTimestamp(), copied, 90, false);

        assertTrue(withImage.hasImage());
        assertFalse(planesOnly.hasImage());
        assertThrows(IllegalStateException.class, planesOnly::getImage);
        assertEquals(withImage.getTimestamp(), planesOnly.getTimestamp());
        assertArrayEquals(UprightFrames.toNv21(image, 90), UprightFrames.toNv21(planesOnly, 90));
        assertTrue(UprightFrames.toBitmap(image, 90, 0)
                .sameAs(UprightFrames.toBitmap(planesOnly, 0)));
        assertTrue(UprightFrames.toBitmap(withImage, 0)
                .sameAs(UprightFrames.toBitmap(planesOnly, 0)));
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

    @Test
    public void aFrameNeedingNoTurnIsLeftAsItIs() {
        assertSame(FRAME, UprightFrames.toNv21(FRAME, 4, 2, 0));
        assertSame(FRAME, UprightFrames.toNv21(FRAME, 4, 2, 360));
    }

    @Test
    public void aQuarterTurnStandsTheLeftColumnOnTop() {
        // Two wide and four high: the left column, bottom first, is the top row.
        assertArrayEquals(new byte[] {
                5, 1,
                6, 2,
                7, 3,
                8, 4,
                10, 11,
                12, 13}, UprightFrames.toNv21(FRAME, 4, 2, 90));
    }

    @Test
    public void aHalfTurnReversesEveryRowAndTheirOrder() {
        assertArrayEquals(new byte[] {
                8, 7, 6, 5,
                4, 3, 2, 1,
                12, 13, 10, 11}, UprightFrames.toNv21(FRAME, 4, 2, 180));
    }

    @Test
    public void threeQuarterTurnsStandTheRightColumnOnTop() {
        assertArrayEquals(new byte[] {
                4, 8,
                3, 7,
                2, 6,
                1, 5,
                12, 13,
                10, 11}, UprightFrames.toNv21(FRAME, 4, 2, 270));
        assertArrayEquals("a turn back is the same turn",
                UprightFrames.toNv21(FRAME, 4, 2, 270), UprightFrames.toNv21(FRAME, 4, 2, -90));
    }

    /**
     * A camera's planes, with rows padded past the frame's width and chroma bytes a pixel
     * apart, are read as the same frame.
     */
    @Test
    public void paddedPlanesAreReadAsTheSameFrame() {
        ByteBuffer y = ByteBuffer.wrap(new byte[] {
                1, 2, 3, 4, 0, 0,
                5, 6, 7, 8, 0, 0});
        // V and U interleaved in one buffer, V first, as many cameras lay them out.
        ByteBuffer chroma = ByteBuffer.wrap(new byte[] {10, 11, 12, 13, 0, 0});
        ByteBuffer v = chroma.duplicate();
        chroma.position(1);
        ByteBuffer u = chroma.slice();
        // The planes' own positions are wherever the camera left them.
        y.position(5);

        for (int degrees : new int[] {0, 90, 180, 270}) {
            byte[] expected = degrees == 0 ? FRAME : UprightFrames.toNv21(FRAME, 4, 2, degrees);
            assertArrayEquals("turned " + degrees, expected,
                    UprightFrames.toNv21(y, 6, 1, u, 6, 2, v, 6, 2, 4, 2, degrees));
        }
    }

    /** Luma read a pixel apart, as a semi-planar buffer can expose it, is read all the same. */
    @Test
    public void spacedLumaIsReadAllTheSame() {
        ByteBuffer y = ByteBuffer.wrap(new byte[] {
                1, 0, 2, 0, 3, 0, 4, 0,
                5, 0, 6, 0, 7, 0, 8, 0});
        ByteBuffer u = ByteBuffer.wrap(new byte[] {11, 13});
        ByteBuffer v = ByteBuffer.wrap(new byte[] {10, 12});

        assertArrayEquals(UprightFrames.toNv21(FRAME, 4, 2, 90),
                UprightFrames.toNv21(y, 8, 2, u, 2, 1, v, 2, 1, 4, 2, 90));
    }

    /** A camera's frame, its rows padded and its chroma either way laid out, as NV21. */
    @Test
    public void aCameraFrameIsCopiedIntoNv21() {
        byte[] nv21 = new byte[WIDTH * HEIGHT * 3 / 2];
        for (int row = 0; row < HEIGHT; row++) {
            for (int col = 0; col < WIDTH; col++) {
                nv21[row * WIDTH + col] = FakeImage.expectedLuma(WIDTH, row, col);
            }
        }
        for (int i = 0; i < WIDTH * HEIGHT / 4; i++) {
            nv21[WIDTH * HEIGHT + i * 2] = FakeImage.expectedV(i);
            nv21[WIDTH * HEIGHT + i * 2 + 1] = FakeImage.expectedU(i);
        }
        for (int stride : new int[] {1, 2}) {
            for (int degrees : new int[] {0, 90, 180, 270}) {
                byte[] expected = degrees == 0 ? nv21
                        : UprightFrames.toNv21(nv21, WIDTH, HEIGHT, degrees);
                assertArrayEquals("stride " + stride + ", turned " + degrees, expected,
                        UprightFrames.toNv21(FakeImage.yuv420(WIDTH, HEIGHT, 4, stride),
                                degrees));
            }
        }
    }
}
