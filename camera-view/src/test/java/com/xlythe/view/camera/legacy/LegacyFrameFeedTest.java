package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.media.FakeImage;
import android.media.Image;
import android.util.Size;

import com.xlythe.view.camera.FrameStream;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * How the old camera's NV21 frames are written into a stream's images: every layout a YUV
 * image's planes come in, and scaled down to a bound.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 23)
public class LegacyFrameFeedTest {
    private static final int WIDTH = 8;
    private static final int HEIGHT = 8;

    /** A preview within the bound keeps its size; a larger one keeps its shape, in even sizes. */
    @Test
    public void framesFitTheBoundKeepingTheirShape() {
        assertEquals(new Size(640, 480), LegacyFrameFeed.fitted(640, 480, null));
        assertEquals(new Size(640, 480), LegacyFrameFeed.fitted(640, 480, new Size(640, 640)));
        assertEquals(new Size(640, 360), LegacyFrameFeed.fitted(1920, 1080, new Size(640, 640)));
        assertEquals(new Size(426, 240), LegacyFrameFeed.fitted(1920, 1080, new Size(640, 240)));
        assertEquals(new Size(2, 2), LegacyFrameFeed.fitted(1920, 1080, new Size(1, 1)));
    }

    /** Interleaved chroma behind padded rows, as a camera's buffers are laid out. */
    @Test
    public void aFrameIsWrittenIntoInterleavedPlanes() {
        Image image = FakeImage.yuv420(WIDTH, HEIGHT, 5, 2);
        LegacyFrameFeed.fill(nv21(), WIDTH, HEIGHT, image);
        assertWritten(image, 1);
    }

    /** Separate chroma planes, as other cameras lay them out. */
    @Test
    public void aFrameIsWrittenIntoSeparatePlanes() {
        Image image = FakeImage.yuv420(WIDTH, HEIGHT, 0, 1);
        LegacyFrameFeed.fill(nv21(), WIDTH, HEIGHT, image);
        assertWritten(image, 1);
    }

    /** Scaled down, each pixel is the nearest of the frame's. */
    @Test
    public void aFrameIsScaledToTheImage() {
        Image image = FakeImage.yuv420(WIDTH / 2, HEIGHT / 2, 3, 2);
        LegacyFrameFeed.fill(nv21(), WIDTH, HEIGHT, image);
        assertWritten(image, 2);
    }

    /**
     * Below API 23 a frame goes over as planes on its own bytes, and one larger than the bound as
     * a copy scaled to it, with each sample the nearest of the frame's.
     */
    @Test
    public void aFrameScaledAsBytesHasTheNearestSamples() {
        byte[] scaled = LegacyFrameFeed.scaled(nv21(), WIDTH, HEIGHT, WIDTH / 2, HEIGHT / 2);
        FrameStream.Plane[] planes = LegacyFrameFeed.planesOf(scaled, WIDTH / 2, HEIGHT / 2);

        for (int y = 0; y < HEIGHT / 2; y++) {
            for (int x = 0; x < WIDTH / 2; x++) {
                assertEquals("luma at " + x + "," + y, luma(x * 2, y * 2), planes[0].getBuffer()
                        .get(y * planes[0].getRowStride() + x * planes[0].getPixelStride()));
            }
        }
        for (int y = 0; y < HEIGHT / 4; y++) {
            for (int x = 0; x < WIDTH / 4; x++) {
                assertEquals("U at " + x + "," + y, u(x * 2, y * 2), planes[1].getBuffer()
                        .get(y * planes[1].getRowStride() + x * planes[1].getPixelStride()));
                assertEquals("V at " + x + "," + y, v(x * 2, y * 2), planes[2].getBuffer()
                        .get(y * planes[2].getRowStride() + x * planes[2].getPixelStride()));
            }
        }
        assertTrue("an app can't write into another reader's bytes",
                planes[0].getBuffer().isReadOnly());
    }

    /**
     * Checks each of {@code image}'s samples is the frame's at {@code scale} times its place.
     */
    private static void assertWritten(Image image, int scale) {
        Image.Plane[] planes = image.getPlanes();
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                assertEquals("luma at " + x + "," + y, luma(x * scale, y * scale),
                        planes[0].getBuffer().get(
                                y * planes[0].getRowStride() + x * planes[0].getPixelStride()));
            }
        }
        for (int y = 0; y < image.getHeight() / 2; y++) {
            for (int x = 0; x < image.getWidth() / 2; x++) {
                assertEquals("U at " + x + "," + y, u(x * scale, y * scale),
                        planes[1].getBuffer().get(
                                y * planes[1].getRowStride() + x * planes[1].getPixelStride()));
                assertEquals("V at " + x + "," + y, v(x * scale, y * scale),
                        planes[2].getBuffer().get(
                                y * planes[2].getRowStride() + x * planes[2].getPixelStride()));
            }
        }
    }

    /** A frame whose every sample says where it is. */
    private static byte[] nv21() {
        byte[] frame = new byte[WIDTH * HEIGHT * 3 / 2];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                frame[y * WIDTH + x] = luma(x, y);
            }
        }
        for (int y = 0; y < HEIGHT / 2; y++) {
            for (int x = 0; x < WIDTH / 2; x++) {
                frame[WIDTH * HEIGHT + y * WIDTH + 2 * x] = v(x, y);
                frame[WIDTH * HEIGHT + y * WIDTH + 2 * x + 1] = u(x, y);
            }
        }
        return frame;
    }

    private static byte luma(int x, int y) {
        return (byte) (y * WIDTH + x);
    }

    private static byte u(int x, int y) {
        return (byte) (100 + y * WIDTH + x);
    }

    private static byte v(int x, int y) {
        return (byte) (200 + y * WIDTH + x);
    }
}
