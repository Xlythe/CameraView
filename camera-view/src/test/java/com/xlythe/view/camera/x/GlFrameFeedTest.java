package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.os.Build;
import android.media.FakeImage;
import android.media.Image;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.FrameStream;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * How frames copied through GL reach a frame stream: their size, their colours in YUV, and the
 * surface and labels each is written with.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class GlFrameFeedTest {
    /** Red, green, blue and alpha bytes of the colours the pictures here are made of. */
    private static final byte[] RED = {(byte) 255, 0, 0, (byte) 255};
    private static final byte[] BLUE = {0, 0, (byte) 255, (byte) 255};
    private static final byte[] WHITE = {(byte) 255, (byte) 255, (byte) 255, (byte) 255};
    private static final byte[] GREY = {(byte) 128, (byte) 128, (byte) 128, (byte) 255};

    /** Red in full-range BT.601, the way a camera's own frames hold it. */
    private static final int[] RED_YUV = {77, 85, 255};
    /** Blue the same way. */
    private static final int[] BLUE_YUV = {29, 255, 107};

    /** The feed under test, closed after each test. */
    @Nullable private GlFrameFeed feed;

    /** The API level the test started on, put back after a test lowers it. */
    private int sdk;

    @Before
    public void setUp() {
        GlFrameFeed.sWriters = null;
        sdk = Build.VERSION.SDK_INT;
    }

    @After
    public void tearDown() throws InterruptedException {
        GlFrameFeed.sWriters = null;
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", sdk);
        if (feed != null) {
            CountDownLatch closed = new CountDownLatch(1);
            feed.close(closed::countDown);
            assertTrue(closed.await(5, TimeUnit.SECONDS));
        }
    }

    /**
     * A frame is written at its own size within the preview's area, or the largest of its shape
     * within the stream's own bound, in even numbers.
     */
    @Test
    public void framesFitTheirBoundKeepingTheirShape() {
        long preview = 1920L * 1080L;
        assertEquals(new Size(1920, 1080), GlFrameFeed.fitted(new Size(1920, 1080), null, preview));
        assertEquals(new Size(1920, 1080), GlFrameFeed.fitted(new Size(3840, 2160), null, preview));
        assertEquals(new Size(1440, 1080), GlFrameFeed.fitted(new Size(1440, 1080), null, preview));
        assertEquals(new Size(640, 360),
                GlFrameFeed.fitted(new Size(1920, 1080), new Size(640, 480), preview));
        assertEquals(new Size(1920, 1080),
                GlFrameFeed.fitted(new Size(1920, 1080), new Size(3840, 2160), preview));
        assertEquals(new Size(1920, 1080), GlFrameFeed.fitted(new Size(1921, 1081), null,
                4000L * 3000L));
        assertEquals(new Size(2, 2),
                GlFrameFeed.fitted(new Size(1920, 1080), new Size(1, 1), preview));
    }

    /** White, grey and the primaries come out as a camera's JPEG-ready frames hold them. */
    @Test
    public void coloursComeOutAsACameraWritesThem() {
        assertColour(WHITE, 255, 128, 128);
        assertColour(GREY, 128, 128, 128);
        assertColour(RED, RED_YUV[0], RED_YUV[1], RED_YUV[2]);
        assertColour(BLUE, BLUE_YUV[0], BLUE_YUV[1], BLUE_YUV[2]);
    }

    /**
     * Each sample lands where it belongs, behind padded rows, in separate chroma planes and in
     * planes interleaved in one buffer, and nothing is written into the padding.
     */
    @Test
    public void aPictureIsWrittenIntoEveryLayoutOfPlanes() {
        for (int uvPixelStride = 1; uvPixelStride <= 2; uvPixelStride++) {
            FakeImage image = FakeImage.yuv420(4, 4, 3, uvPixelStride);
            Image.Plane[] planes = image.getPlanes();
            GlFrameFeed.toYuv(halves(4, 4, 2), 4 * 4 + 2 * 4, 4, 4, plane(planes[0]),
                    plane(planes[1]), plane(planes[2]));
            assertHalves(image, "uv pixel stride " + uvPixelStride);
        }
    }

    /**
     * A chroma sample is the mean of the four pixels it covers, so a sample over red and blue
     * is their mix rather than either.
     */
    @Test
    public void chromaIsTheMeanOfThePixelsItCovers() {
        // Red on the left half of each pair of columns, blue on the right.
        ByteBuffer rgba = ByteBuffer.allocate(2 * 2 * 4);
        rgba.put(RED).put(BLUE).put(RED).put(BLUE).rewind();
        FakeImage image = FakeImage.yuv420(2, 2, 0, 1);
        Image.Plane[] planes = image.getPlanes();

        GlFrameFeed.toYuv(rgba, 8, 2, 2, plane(planes[0]), plane(planes[1]), plane(planes[2]));

        assertEquals(RED_YUV[0], planes[0].getBuffer().get(0) & 0xFF);
        assertEquals(BLUE_YUV[0], planes[0].getBuffer().get(1) & 0xFF);
        // ((-43 * 510 - 85 * 0 + 128 * 510 + 512) >> 10) + 128, and the same for V.
        assertEquals(170, planes[1].getBuffer().get(0) & 0xFF);
        assertEquals(181, planes[2].getBuffer().get(0) & 0xFF);
    }

    /**
     * A copy is written into the stream's surface as an image, with the copy's time and the
     * labels of the lens it came from. The surface is asked for once while those hold; a new
     * lens asks again and keeps the writer for the same surface, and a new size gets a new
     * surface and a new writer.
     */
    @Test
    public void aCopyIsWrittenIntoTheStreamsSurfaceWithItsLabels() {
        Stream stream = new Stream();
        FakeWriters writers = new FakeWriters(stream);
        GlFrameFeed.sWriters = writers;
        feed = new GlFrameFeed(stream, 1920L * 1080L);

        feed.feed(copy(4, 4, 7_000L), 90, false);
        feed.feed(copy(4, 4, 8_000L), 90, false);

        assertEquals("asked once while the size and the lens hold", 1, stream.asked.size());
        assertEquals("4x4 at 90, not flipped", stream.asked.get(0));
        assertEquals(1, writers.made.size());
        FakeWriter writer = writers.made.get(0);
        assertSame(stream.surface, writer.surface);
        assertEquals(2, writer.queued.size());
        assertEquals(7_000L, writer.queued.get(0).getTimestamp());
        assertEquals(8_000L, writer.queued.get(1).getTimestamp());
        assertHalves(writer.queued.get(0), "the first copy");

        feed.feed(copy(4, 4, 9_000L), 270, true);
        assertEquals("4x4 at 270, flipped", stream.asked.get(1));
        assertEquals("the same surface keeps its writer", 1, writers.made.size());
        assertFalse(writer.closed);

        stream.surface = newSurface();
        feed.feed(copy(6, 4, 10_000L), 270, true);
        assertEquals("6x4 at 270, flipped", stream.asked.get(2));
        assertEquals(2, writers.made.size());
        assertTrue("the old surface is let go", writer.closed);
        assertSame(stream.surface, writers.made.get(1).surface);
    }

    /** Below API 23, which has no ImageWriter, a copy is handed over as its planes. */
    @Test
    public void belowApi23ACopyIsHandedOverAsPlanes() {
        Stream stream = new Stream();
        feed = new GlFrameFeed(stream, 1920L * 1080L);
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 22);

        feed.feed(copy(4, 4, 7_000L), 90, true);

        assertTrue("no surface is asked for", stream.asked.isEmpty());
        assertEquals(1, stream.offered.size());
        Offered offered = stream.offered.get(0);
        assertEquals(7_000L, offered.timestampNanos);
        assertEquals(90, offered.orientation);
        assertTrue(offered.flipped);
        FrameStream.Plane[] planes = offered.planes;
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 4; x++) {
                assertEquals("luma at " + x + "," + y, (x < 2 ? RED_YUV : BLUE_YUV)[0],
                        sample(planes[0], x, y));
            }
        }
        for (int y = 0; y < 2; y++) {
            for (int x = 0; x < 2; x++) {
                int[] expected = x == 0 ? RED_YUV : BLUE_YUV;
                assertEquals("U at " + x + "," + y, expected[1], sample(planes[1], x, y));
                assertEquals("V at " + x + "," + y, expected[2], sample(planes[2], x, y));
            }
        }
        assertTrue("an app can't write into the planes", planes[0].getBuffer().isReadOnly());
    }

    /** Converts a 1x1 picture of one colour and checks its samples. */
    private static void assertColour(byte[] colour, int y, int u, int v) {
        FakeImage image = FakeImage.yuv420(2, 2, 0, 1);
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer rgba = ByteBuffer.allocate(2 * 2 * 4);
        for (int i = 0; i < 4; i++) {
            rgba.put(colour);
        }
        rgba.rewind();
        GlFrameFeed.toYuv(rgba, 8, 2, 2, plane(planes[0]), plane(planes[1]), plane(planes[2]));
        assertEquals("Y", y, planes[0].getBuffer().get(0) & 0xFF);
        assertEquals("U", u, planes[1].getBuffer().get(0) & 0xFF);
        assertEquals("V", v, planes[2].getBuffer().get(0) & 0xFF);
    }

    /**
     * A picture red on its left half and blue on its right, in RGBA rows padded with
     * {@code paddingPixels} pixels of green, which a conversion reading them would show.
     */
    private static ByteBuffer halves(int width, int height, int paddingPixels) {
        ByteBuffer rgba = ByteBuffer.allocate((width + paddingPixels) * 4 * height);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width + paddingPixels; x++) {
                rgba.put(x >= width ? FakeImage.POISON_RGBA : x < width / 2 ? RED : BLUE);
            }
        }
        rgba.rewind();
        return rgba;
    }

    /** An RGBA copy of {@link #halves}, as a reader GL drew into holds it. */
    private static Image copy(int width, int height, long timestampNanos) {
        ByteBuffer pixels = halves(width, height, 2);
        byte[] bytes = new byte[pixels.remaining()];
        pixels.get(bytes);
        FakeImage image = FakeImage.rgbaPixels(width, height, (width + 2) * 4, bytes);
        image.setTimestamp(timestampNanos);
        return image;
    }

    /** Checks an image holds {@link #halves}, and that its luma padding is untouched. */
    private static void assertHalves(Image image, String what) {
        Image.Plane[] planes = image.getPlanes();
        int width = image.getWidth();
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < width; x++) {
                assertEquals(what + ": luma at " + x + "," + y,
                        (x < width / 2 ? RED_YUV : BLUE_YUV)[0], sample(plane(planes[0]), x, y));
            }
            for (int pad = width; pad < planes[0].getRowStride(); pad++) {
                assertEquals(what + ": padding at " + pad + "," + y, FakeImage.POISON,
                        planes[0].getBuffer().get(y * planes[0].getRowStride() + pad));
            }
        }
        for (int y = 0; y < image.getHeight() / 2; y++) {
            for (int x = 0; x < width / 2; x++) {
                int[] expected = x < width / 4 ? RED_YUV : BLUE_YUV;
                assertEquals(what + ": U at " + x + "," + y, expected[1],
                        sample(plane(planes[1]), x, y));
                assertEquals(what + ": V at " + x + "," + y, expected[2],
                        sample(plane(planes[2]), x, y));
            }
        }
    }

    private static int sample(FrameStream.Plane plane, int x, int y) {
        return plane.getBuffer().get(y * plane.getRowStride() + x * plane.getPixelStride())
                & 0xFF;
    }

    private static FrameStream.Plane plane(Image.Plane plane) {
        return new FrameStream.Plane(
                plane.getBuffer(), plane.getRowStride(), plane.getPixelStride());
    }

    private static Surface newSurface() {
        return new Surface(new SurfaceTexture(0));
    }

    /** A frame stream that records what it is asked and handed. */
    private static final class Stream implements FrameStream.FrameSurfaceProvider {
        /** The surface it gives, which a test may change. */
        volatile Surface surface = newSurface();
        /** Each surface asked for, as "WxH at R, flipped or not". */
        final List<String> asked = new ArrayList<>();
        /** The size the surface was last asked for at. */
        volatile int width;
        /** The height it was last asked for at. */
        volatile int height;
        /** Each frame handed over as planes. */
        final List<Offered> offered = new ArrayList<>();

        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            asked.add(width + "x" + height + " at " + orientation
                    + (flipped ? ", flipped" : ", not flipped"));
            this.width = width;
            this.height = height;
            return surface;
        }

        @Override
        public int getImageFormat() {
            return ImageFormat.YUV_420_888;
        }

        @Override
        public void offerFrame(@NonNull Image image, int orientation, boolean flipped,
                @NonNull Runnable release) {
            throw new AssertionError("a copy is written into the surface");
        }

        @Override
        public void offerPlanes(int width, int height, int format, long timestampNanos,
                @NonNull FrameStream.Plane[] planes, int orientation, boolean flipped,
                @NonNull Runnable release) {
            offered.add(new Offered(timestampNanos, planes, orientation, flipped));
            release.run();
        }
    }

    /** A frame handed over as planes. */
    private static final class Offered {
        final long timestampNanos;
        final FrameStream.Plane[] planes;
        final int orientation;
        final boolean flipped;

        Offered(long timestampNanos, FrameStream.Plane[] planes, int orientation,
                boolean flipped) {
            this.timestampNanos = timestampNanos;
            this.planes = planes;
            this.orientation = orientation;
            this.flipped = flipped;
        }
    }

    /** Makes {@link FakeWriter}s for a stream's surface at its size, keeping each. */
    private static final class FakeWriters implements GlFrameFeed.Writers {
        /** The stream whose surfaces are written into. */
        final Stream stream;
        /** Every writer made, in order. */
        final List<FakeWriter> made = new ArrayList<>();

        FakeWriters(Stream stream) {
            this.stream = stream;
        }

        @NonNull
        @Override
        public GlFrameFeed.Writer writerFor(@NonNull Surface surface) {
            FakeWriter writer = new FakeWriter(surface, stream.width, stream.height);
            made.add(writer);
            return writer;
        }
    }

    /** Hands out padded, interleaved images of its surface's size, and keeps those queued. */
    private static final class FakeWriter implements GlFrameFeed.Writer {
        /** The surface written into. */
        final Surface surface;
        /** The size of its images. */
        final int width;
        /** Their height. */
        final int height;
        /** Every image queued, in order. */
        final List<Image> queued = new ArrayList<>();
        /** Whether it was let go. */
        boolean closed;

        FakeWriter(Surface surface, int width, int height) {
            this.surface = surface;
            this.width = width;
            this.height = height;
        }

        @NonNull
        @Override
        public Image dequeueInputImage() {
            return FakeImage.yuv420(width, height, 3, 2);
        }

        @Override
        public void queueInputImage(@NonNull Image image) {
            queued.add(image);
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
