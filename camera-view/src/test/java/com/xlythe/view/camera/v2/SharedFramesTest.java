package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.graphics.ImageFormat;
import android.media.FakeImage;
import android.media.Image;
import android.media.ImageReader;
import android.os.Looper;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Frame streams attached at once sharing the one stream a Camera2 session has room for (#455):
 * every frame reaches every stream, and goes back to the camera once all have let it go.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowInjectableImageReader.class})
public class SharedFramesTest {
    /** Reads frames as text recognition does: any size. */
    private Stream text;
    /** Reads frames as an app's analyzer might: capped. */
    private Stream analysis;
    /** The shared frames under test. */
    private SharedFrames shared;

    @Before
    public void setUp() {
        ShadowInjectableImageReader.reset();
        text = new Stream(null);
        analysis = new Stream(new Size(640, 480));
        shared = new SharedFrames(text, analysis);
    }

    @After
    public void tearDown() {
        shared.close();
    }

    /** A frame the camera writes reaches both streams, and goes back once both let it go. */
    @Test
    public void aFrameReachesEveryStreamAndGoesBackOnceAllLetGo() {
        ImageReader reader = readerFor(shared.getSurface(640, 480, 90, true));
        FakeImage frame = FakeImage.yuv(640, 480);

        write(reader, frame);

        assertEquals(1, text.frames.size());
        assertEquals(1, analysis.frames.size());
        assertSame(frame, text.frames.get(0).image);
        assertSame(frame, analysis.frames.get(0).image);
        assertEquals(90, text.frames.get(0).orientation);
        assertTrue(analysis.frames.get(0).flipped);
        text.releaseAll();
        assertFalse("one stream still reads it", frame.isClosed());
        analysis.releaseAll();
        assertTrue("given back once both let go", frame.isClosed());
    }

    /** A frame a backend reads itself is shared the same way, and given back once. */
    @Test
    public void aFrameTheBackendHandsOverIsSharedAndGivenBackOnce() {
        FakeImage frame = FakeImage.yuv(640, 480);
        AtomicInteger givenBack = new AtomicInteger();

        shared.offerFrame(frame, 270, false, givenBack::incrementAndGet);

        assertSame(frame, text.frames.get(0).image);
        assertSame(frame, analysis.frames.get(0).image);
        assertEquals(270, analysis.frames.get(0).orientation);
        analysis.releaseAll();
        assertEquals(0, givenBack.get());
        text.releaseAll();
        assertEquals(1, givenBack.get());
    }

    /** The frames fit inside every cap, side by side; with no cap there is none. */
    @Test
    public void theFramesFitEveryStreamsCap() {
        assertEquals(new Size(640, 480), shared.getMaxSize());
        shared.add(new Stream(new Size(1920, 360)));
        assertEquals(new Size(640, 360), shared.getMaxSize());

        SharedFrames uncapped = new SharedFrames(new Stream(null), new Stream(null));
        try {
            assertNull(uncapped.getMaxSize());
        } finally {
            uncapped.close();
        }
    }

    /** Only streams reading the same format share. */
    @Test
    public void onlyTheSameFormatIsShared() {
        assertEquals(ImageFormat.YUV_420_888, shared.getImageFormat());
        assertTrue(shared.canShareWith(new Stream(null)));
        assertFalse(shared.canShareWith(new Stream(null, ImageFormat.PRIVATE)));
    }

    /** A stream let go is handed no more frames; the rest go on. */
    @Test
    public void aStreamLetGoIsHandedNoMoreFrames() {
        ImageReader reader = readerFor(shared.getSurface(640, 480, 0, false));

        assertTrue(shared.remove(analysis));
        assertFalse(shared.remove(analysis));
        write(reader, FakeImage.yuv(640, 480));

        assertEquals(1, text.frames.size());
        assertEquals(0, analysis.frames.size());
        assertFalse(shared.isEmpty());
        assertTrue(shared.remove(text));
        assertTrue(shared.isEmpty());
    }

    /**
     * While the streams hold as many frames as they may, the newest waits in the reader, so the
     * camera always has a buffer to write into, and is handed out once one is let go.
     */
    @Test
    public void framesWaitWhileTheStreamsHoldAllTheyMay() {
        ImageReader reader = readerFor(shared.getSurface(640, 480, 0, false));
        for (int i = 0; i < SharedFrames.MAX_HELD; i++) {
            write(reader, FakeImage.yuv(640, 480));
        }
        FakeImage waiting = FakeImage.yuv(640, 480);

        write(reader, waiting);
        assertEquals(SharedFrames.MAX_HELD, text.frames.size());

        text.frames.get(0).release.run();
        analysis.frames.get(0).release.run();
        idleSharedThread();
        assertEquals(SharedFrames.MAX_HELD + 1, text.frames.size());
        assertSame(waiting, text.frames.get(SharedFrames.MAX_HELD).image);
    }

    /**
     * A new size gets a reader of its own. The old one closes once the camera writes into the new
     * one and the streams let go of its frames, since closing it would take them back.
     */
    @Test
    public void aNewSizeGetsANewReaderAndTheOldClosesOnceItsFramesAreBack() {
        Surface first = shared.getSurface(640, 480, 0, false);
        ImageReader firstReader = readerFor(first);
        assertSame("the same size keeps its reader", first,
                shared.getSurface(640, 480, 90, true));
        write(firstReader, FakeImage.yuv(640, 480));
        int open = ShadowInjectableImageReader.openReaderCount();

        Surface second = shared.getSurface(320, 240, 90, true);
        assertNotSame(first, second);
        write(readerFor(second), FakeImage.yuv(320, 240));
        assertEquals("the first still has a frame out", open + 1,
                ShadowInjectableImageReader.openReaderCount());

        text.frames.get(0).release.run();
        analysis.frames.get(0).release.run();
        assertEquals(open, ShadowInjectableImageReader.openReaderCount());
    }

    /** Closed, no surface is given out, and each reader closes once its frames are back. */
    @Test
    public void closingGivesNoMoreSurfacesAndClosesTheReaders() {
        ImageReader reader = readerFor(shared.getSurface(640, 480, 0, false));
        write(reader, FakeImage.yuv(640, 480));
        int open = ShadowInjectableImageReader.openReaderCount();

        shared.close();

        assertThrows(IllegalStateException.class, () -> shared.getSurface(640, 480, 0, false));
        assertEquals("a frame is still out", open, ShadowInjectableImageReader.openReaderCount());
        text.releaseAll();
        analysis.releaseAll();
        assertEquals(open - 1, ShadowInjectableImageReader.openReaderCount());
    }

    /** The reader a surface belongs to. */
    @NonNull
    private static ImageReader readerFor(@NonNull Surface surface) {
        ImageReader reader = ShadowInjectableImageReader.latestReader(ImageFormat.YUV_420_888);
        assertNotNull(reader);
        assertSame(surface, reader.getSurface());
        return reader;
    }

    /** Has the camera write a frame into a reader, and the shared frames take it. */
    private void write(@NonNull ImageReader reader, @NonNull Image frame) {
        ShadowInjectableImageReader.offerImage(reader, frame);
        idleSharedThread();
    }

    /** Runs what the shared frames' own thread has been handed. */
    private void idleSharedThread() {
        android.os.HandlerThread thread = ReflectionHelpers.getField(shared, "mThread");
        Looper looper = thread.getLooper();
        shadowOf(looper).idle();
    }

    /** A frame stream, keeping each frame it is handed until a test lets it go. */
    private static final class Stream implements FrameStream.FrameSurfaceProvider {
        /** Its cap, or null. */
        @Nullable private final Size mMaxSize;
        /** What it reads. */
        private final int mImageFormat;
        /** The frames handed to it, in order. */
        final List<Offered> frames = new ArrayList<>();

        Stream(@Nullable Size maxSize) {
            this(maxSize, ImageFormat.YUV_420_888);
        }

        Stream(@Nullable Size maxSize, int imageFormat) {
            mMaxSize = maxSize;
            mImageFormat = imageFormat;
        }

        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            throw new AssertionError("a shared stream is handed frames, not asked for a surface");
        }

        @Nullable
        @Override
        public Size getMaxSize() {
            return mMaxSize;
        }

        @Override
        public int getImageFormat() {
            return mImageFormat;
        }

        @Override
        public synchronized void offerFrame(@NonNull Image image, int orientation,
                boolean flipped, @NonNull Runnable release) {
            frames.add(new Offered(image, orientation, flipped, release));
        }

        /** Lets go of every frame it was handed. */
        void releaseAll() {
            for (Offered frame : new ArrayList<>(frames)) {
                frame.release.run();
            }
        }
    }

    /** A frame handed to a stream. */
    private static final class Offered {
        final Image image;
        final int orientation;
        final boolean flipped;
        final Runnable release;

        Offered(Image image, int orientation, boolean flipped, Runnable release) {
            this.image = image;
            this.orientation = orientation;
            this.flipped = flipped;
            this.release = release;
        }
    }
}
