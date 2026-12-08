package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.media.FakeImage;
import android.media.Image;
import android.media.ImageReader;
import android.os.Looper;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.Nullable;

import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.stream.VideoRecorder;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The frame pump behind {@link CameraView#startFrameAnalysis}.
 *
 * <p>Driven through the same {@link VideoRecorder.Canvas} contract the backends implement, with a
 * fake standing in for the camera: it asks for a surface the way a backend does, from a thread of
 * its own, and the frames are then handed to the reader directly.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowInjectableImageReader.class})
public class FrameStreamTest {
    /** How long a test waits for the pump thread to get somewhere. */
    private static final long TIMEOUT_SECONDS = 5;
    /**
     * Within this a close that waits for nothing has returned: two thirds of the 300 ms close()
     * waits for the pump, which a close that waited would take at the least.
     */
    private static final long CLOSED_AT_ONCE_MILLIS = 200;

    private final List<FrameStream> mStreams = Collections.synchronizedList(new ArrayList<>());

    @Before
    public void setUp() {
        ShadowInjectableImageReader.reset();
    }

    @After
    public void tearDown() {
        for (FrameStream stream : new ArrayList<>(mStreams)) {
            stream.close();
        }
    }

    /**
     * A backend that reports frames of a fixed shape, asking for the surface off-thread.
     *
     * <p>Off-thread matters: the provider blocks until the stream hands back a surface, and the
     * stream is the one calling attachSurface, so a backend that asked on the caller's thread
     * would deadlock. Real backends ask from their camera thread.</p>
     */
    private static class FakeCanvas implements VideoRecorder.Canvas {
        private final int mWidth;
        private final int mHeight;
        private final int mOrientation;
        private final boolean mFlipped;

        final CountDownLatch attached = new CountDownLatch(1);
        /** Counted down as the stream starts to give the surface back. */
        final CountDownLatch detaching = new CountDownLatch(1);
        final CountDownLatch detached = new CountDownLatch(1);
        /**
         * Held until counted down, as a camera that takes a while to let go of the surface, or
         * null to let go at once.
         */
        @Nullable CountDownLatch letGo;
        final AtomicReference<Size> requestedMaxSize = new AtomicReference<>();
        /** The stream's provider, once attached. */
        final AtomicReference<VideoRecorder.SurfaceProvider> provider = new AtomicReference<>();

        FakeCanvas(int width, int height, int orientation, boolean flipped) {
            mWidth = width;
            mHeight = height;
            mOrientation = orientation;
            mFlipped = flipped;
        }

        @Override
        public void attachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
            provider.set(surfaceProvider);
            requestedMaxSize.set(surfaceProvider.getMaxSize());
            Thread camera = new Thread(() -> {
                Surface surface = surfaceProvider.getSurface(
                        mWidth, mHeight, mOrientation, mFlipped);
                assertNotNull("the stream has to supply a surface", surface);
                attached.countDown();
            }, "FakeCanvas");
            camera.setDaemon(true);
            camera.start();
        }

        @Override
        public void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
            detaching.countDown();
            if (letGo != null) {
                awaitQuietly(letGo);
            }
            detached.countDown();
        }

        /**
         * Asks for the surface again, from a thread of its own, as a backend does when it
         * rebuilds its session for another lens.
         */
        Surface askAgain(int width, int height, int orientation, boolean flipped)
                throws InterruptedException {
            AtomicReference<Surface> surface = new AtomicReference<>();
            Thread camera = new Thread(() -> surface.set(
                    provider.get().getSurface(width, height, orientation, flipped)),
                    "FakeCanvas");
            camera.setDaemon(true);
            camera.start();
            camera.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            assertNotNull("the stream has to supply a surface", surface.get());
            return surface.get();
        }
    }

    /** An analyzer that keeps every frame's description, to wait on from the test. */
    private static final class FrameCollector implements FrameStream.Analyzer {
        /** Every frame analyzed, in order. */
        private final List<FrameStream.Frame> mFrames = new ArrayList<>();

        @Override
        public synchronized void onFrame(FrameStream.Frame frame) {
            mFrames.add(frame);
            notifyAll();
        }

        /** Waits until this many frames have been analyzed, and returns the last of them. */
        synchronized FrameStream.Frame await(int count) throws InterruptedException {
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
            while (mFrames.size() < count && System.currentTimeMillis() < deadline) {
                wait(Math.max(1, deadline - System.currentTimeMillis()));
            }
            assertTrue("only " + mFrames.size() + " of " + count + " frames were analyzed",
                    mFrames.size() >= count);
            return mFrames.get(count - 1);
        }

        /** How many frames have been analyzed. */
        synchronized int count() {
            return mFrames.size();
        }
    }

    @Test
    public void framesCarryTheirSizeRotationAndLens() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 90, true);
        List<FrameStream.Frame> seen = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch analyzed = new CountDownLatch(1);
        FrameStream stream = start(canvas, frame -> {
            seen.add(frame);
            analyzed.countDown();
        }, new FrameStream.Params());

        ImageReader reader = awaitReader(canvas);
        ShadowInjectableImageReader.offerImage(reader, FakeImage.yuv(640, 480));

        assertTrue("expected the analyzer to be called",
                analyzed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        FrameStream.Frame frame = seen.get(0);
        assertEquals(640, frame.getWidth());
        assertEquals(480, frame.getHeight());
        assertEquals("the sensor rotation the backend reported", 90, frame.getRotationDegrees());
        assertTrue("a front camera's frames are mirrored", frame.isMirrored());
        assertEquals("upright the frame is portrait",
                new Size(480, 640), frame.getUprightSize());
        assertTrue(stream.isAnalyzing());
    }

    /** The image belongs to the camera, so it is recycled as soon as the analyzer returns. */
    @Test
    public void theImageIsReleasedAfterEachFrame() throws Exception {
        FakeCanvas canvas = new FakeCanvas(320, 240, 0, false);
        AtomicReference<FakeImage> analyzed = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        start(canvas, frame -> {
            analyzed.set((FakeImage) frame.getImage());
            assertFalse("the image is live inside onFrame",
                    ((FakeImage) frame.getImage()).isClosed());
            done.countDown();
        }, new FrameStream.Params());

        ImageReader reader = awaitReader(canvas);
        FakeImage image = FakeImage.yuv(320, 240);
        ShadowInjectableImageReader.offerImage(reader, image);

        assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        // The pump closes it right after onFrame returns, so give it a moment to come back round.
        assertTrue("the image has to be released back to the camera",
                awaitClosed(analyzed.get()));
    }

    /** An analyzer that throws costs its frame, not the stream. */
    @Test
    public void anAnalyzerThatThrowsDoesNotStopTheStream() throws Exception {
        FakeCanvas canvas = new FakeCanvas(320, 240, 0, false);
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(2);
        FrameStream stream = start(canvas, frame -> {
            first.countDown();
            second.countDown();
            throw new IllegalStateException("analysis blew up");
        }, new FrameStream.Params());

        ImageReader reader = awaitReader(canvas);
        ShadowInjectableImageReader.offerImage(reader, FakeImage.yuv(320, 240));
        assertTrue(first.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        // Offered until one lands: the stream keeps only the newest frame, so one offered while
        // the analyzer is still inside onFrame is dropped by design.
        long deadline = System.currentTimeMillis() + TIMEOUT_SECONDS * 1_000;
        while (second.getCount() > 0 && System.currentTimeMillis() < deadline) {
            ShadowInjectableImageReader.offerImage(reader, FakeImage.yuv(320, 240));
            second.await(50, TimeUnit.MILLISECONDS);
        }

        assertTrue("the stream stopped delivering after an analyzer threw",
                second.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue(stream.isAnalyzing());
    }

    /** Only the newest frame is kept, so a slow analyzer drops frames instead of lagging. */
    @Test
    public void onlyTheNewestFrameIsDelivered() throws Exception {
        FakeCanvas canvas = new FakeCanvas(320, 240, 0, false);
        List<Long> timestamps = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch done = new CountDownLatch(1);
        start(canvas, frame -> {
            timestamps.add(frame.getImage().getTimestamp());
            done.countDown();
        }, new FrameStream.Params());

        ImageReader reader = awaitReader(canvas);
        FakeImage stale = FakeImage.yuv(320, 240);
        FakeImage newest = FakeImage.yuv(320, 240);
        ShadowInjectableImageReader.offerImage(reader, stale);
        ShadowInjectableImageReader.offerImage(reader, newest);

        assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("the newest frame is the one analyzed",
                newest.getTimestamp(), (long) timestamps.get(0));
        assertTrue("and the stale one is returned to the camera", awaitClosed(stale));
    }

    /** The cap an analyzer asks for is the one the backend is given. */
    @Test
    public void theRequestedMaxSizeReachesTheBackend() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 0, false);
        start(canvas, frame -> {}, new FrameStream.Params().setMaxSize(new Size(320, 240)));

        canvas.attached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals(new Size(320, 240), canvas.requestedMaxSize.get());
    }

    @Test
    public void closingGivesTheSurfaceBack() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 0, false);
        FrameStream stream = start(canvas, frame -> {}, new FrameStream.Params());
        awaitReader(canvas);

        stream.close();

        assertTrue("the backend has to be told the surface is going",
                canvas.detached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertFalse(stream.isAnalyzing());
    }

    /**
     * Closed on the main thread, the stream lets the camera go before close() returns, so a
     * session rebuilt without it is on its way before anything asked for next. The pump's own
     * detach waits on the main thread, which close() holds while it waits for the pump.
     */
    @Test
    public void closingOnTheMainThreadLetsTheCameraGoAtOnce() throws Exception {
        List<Thread> detachedOn = new CopyOnWriteArrayList<>();
        FakeCanvas canvas = new FakeCanvas(640, 480, 0, false) {
            @Override
            public void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
                detachedOn.add(Thread.currentThread());
                super.detachSurface(surfaceProvider);
            }
        };
        FrameStream stream = start(canvas, frame -> {}, new FrameStream.Params());
        awaitReader(canvas);
        assertSame("the test runs on the main thread", Looper.getMainLooper().getThread(),
                Thread.currentThread());

        stream.close();

        assertFalse("told before close() returned", detachedOn.isEmpty());
        assertSame("by the main thread itself", Thread.currentThread(), detachedOn.get(0));
    }

    /**
     * A stream stopped before its thread hands the surface over never hands it over. The camera
     * would otherwise rebuild its session around a stream that reads nothing, and the next
     * stream would share its frames with it. Stopped straight after it starts, the stream's
     * thread has rarely got that far, so a few rounds catch a stream that hands it over anyway.
     */
    @Test
    public void aStreamStoppedBeforeItAttachesNeverAttaches() throws Exception {
        for (int round = 0; round < 20; round++) {
            AtomicBoolean stopped = new AtomicBoolean();
            AtomicBoolean attachedAfterStopping = new AtomicBoolean();
            FakeCanvas canvas = new FakeCanvas(640, 480, 0, false) {
                @Override
                public void attachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
                    if (stopped.get()) {
                        attachedAfterStopping.set(true);
                    }
                    super.attachSurface(surfaceProvider);
                }
            };
            Set<Thread> threadsBefore = new HashSet<>(Thread.getAllStackTraces().keySet());
            FrameStream stream = start(canvas, frame -> {}, new FrameStream.Params());

            stream.closeWithoutWaiting();
            stopped.set(true);

            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (!threadsBefore.contains(thread)
                        && "CameraView-FrameAnalysis".equals(thread.getName())) {
                    thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
                }
            }
            assertFalse("round " + round + ": the stream attached after it was stopped",
                    attachedAfterStopping.get());
        }
    }

    @Test
    public void startingTwiceIsIgnored() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 0, false);
        FrameStream stream = start(canvas, frame -> {}, new FrameStream.Params());
        awaitReader(canvas);

        stream.start();

        // Still running, and the surface it already has was never handed back.
        assertTrue(stream.isAnalyzing());
        assertEquals("a second start must not detach anything",
                1, canvas.detached.getCount());
    }

    /** Without a view there is nothing to map onto, which is an answer rather than a crash. */
    @Test
    public void aStreamWithNoViewHasNoTransform() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 90, false);
        AtomicReference<Matrix> transform = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        start(canvas, frame -> {
            transform.set(frame.getFrameToViewTransform());
            done.countDown();
        }, new FrameStream.Params());

        ShadowInjectableImageReader.offerImage(awaitReader(canvas), FakeImage.yuv(640, 480));

        assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue(transform.get().isIdentity());
    }

    /**
     * A lens switch rebuilds the backend's session, which asks for the surface again with the
     * new lens's size, rotation and facing. The frames after it are read from a reader of the new
     * size and carry the new rotation and mirroring; the old reader stays open until the camera
     * has moved over, and is closed then.
     */
    @Test
    public void aLensSwitchBringsTheNewLenssSizeRotationAndMirroring() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 90, false);
        FrameCollector frames = new FrameCollector();
        start(canvas, frames, new FrameStream.Params());
        ImageReader back = awaitReader(canvas);
        ShadowInjectableImageReader.offerImage(back, FakeImage.yuv(640, 480));
        FrameStream.Frame first = frames.await(1);
        assertEquals(90, first.getRotationDegrees());
        assertFalse(first.isMirrored());

        Surface surface = canvas.askAgain(480, 360, 270, true);

        ImageReader front = ShadowInjectableImageReader.latestReader();
        assertNotNull(front);
        assertNotSame("a new size needs a reader of that size", back, front);
        assertSame(front.getSurface(), surface);
        assertEquals(480, front.getWidth());
        assertEquals(360, front.getHeight());
        assertEquals("the old reader stays open until the camera writes to the new one",
                2, ShadowInjectableImageReader.openReaderCount());

        ShadowInjectableImageReader.offerImage(front, FakeImage.yuv(480, 360));
        FrameStream.Frame after = frames.await(2);
        assertEquals(480, after.getWidth());
        assertEquals(360, after.getHeight());
        assertEquals("the new lens's rotation", 270, after.getRotationDegrees());
        assertTrue("a front camera's frames are mirrored", after.isMirrored());
        assertTrue("the old reader is closed once the camera has moved over",
                awaitOpenReaders(1));
    }

    /**
     * A lens that writes the same size keeps the reader the camera already has, and the frames
     * after the switch carry the new lens's rotation and mirroring.
     */
    @Test
    public void aLensSwitchAtTheSameSizeKeepsTheReader() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 90, false);
        FrameCollector frames = new FrameCollector();
        start(canvas, frames, new FrameStream.Params());
        ImageReader reader = awaitReader(canvas);

        Surface surface = canvas.askAgain(640, 480, 270, true);

        assertSame("the same reader", reader.getSurface(), surface);
        assertEquals(1, ShadowInjectableImageReader.openReaderCount());
        ShadowInjectableImageReader.offerImage(reader, FakeImage.yuv(640, 480));
        FrameStream.Frame frame = frames.await(1);
        assertEquals(270, frame.getRotationDegrees());
        assertTrue(frame.isMirrored());
    }

    /**
     * A frame being analyzed keeps its image and its reader while the backend moves to another
     * surface and the stream is closed from another thread: only the pump closes either, once
     * the analyzer has returned.
     */
    @Test
    public void aFrameBeingAnalyzedOutlivesARebindAndAClose() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 90, false);
        CountDownLatch analyzing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        FrameStream stream = start(canvas, frame -> {
            analyzing.countDown();
            // Held through the interrupt a close sends the pump, as a detector busy in native
            // code would be.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            boolean interrupted = false;
            while (finish.getCount() > 0 && System.nanoTime() < deadline) {
                try {
                    finish.await(10, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }, new FrameStream.Params());
        ImageReader reader = awaitReader(canvas);
        FakeImage image = FakeImage.yuv(640, 480);
        ShadowInjectableImageReader.offerImage(reader, image);
        assertTrue(analyzing.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        // A recording's rebind hands the stream a surface of another size, and the camera
        // closes the stream; both while the analyzer holds the frame.
        canvas.askAgain(576, 1280, 0, false);
        Thread closer = new Thread(stream::close, "closer");
        closer.start();
        closer.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));

        assertFalse("the frame's image is still the analyzer's", image.isClosed());
        assertEquals("and so is its reader", 2, ShadowInjectableImageReader.openReaderCount());

        finish.countDown();
        assertTrue("the image goes once the analyzer returns", awaitClosed(image));
        assertTrue("and every reader with it", awaitOpenReaders(0));
    }

    /**
     * A frame that reaches the reader while the camera lets go of the surface is let go too,
     * unread: the camera writes there until its session without the reader is up, and a reader
     * nobody empties holds up the camera's other streams.
     */
    @Test
    public void framesArrivingWhileTheSurfaceGoesAreLetGo() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 0, false);
        canvas.letGo = new CountDownLatch(1);
        FrameCollector frames = new FrameCollector();
        FrameStream stream = start(canvas, frames, new FrameStream.Params());
        ImageReader reader = awaitReader(canvas);

        Thread closer = new Thread(stream::close, "closer");
        closer.start();
        assertTrue(canvas.detaching.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        FakeImage image = FakeImage.yuv(640, 480);
        ShadowInjectableImageReader.offerImage(reader, image);

        assertTrue("the frame is let go while the surface goes", awaitClosed(image));
        assertEquals("unread", 0, frames.count());
        assertEquals("from a reader still open", 1, ShadowInjectableImageReader.openReaderCount());
        canvas.letGo.countDown();
        assertTrue(canvas.detached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue("the reader closes once the camera has let go", awaitOpenReaders(0));
        closer.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
    }

    /**
     * While the analyzer is busy with a frame, the frames the camera writes meanwhile are taken
     * in as they land and all but the newest let go at once, so the camera never runs out of
     * buffers. The newest is analyzed next.
     */
    @Test
    public void framesArrivingWhileOneIsAnalyzedAreTakenInKeepingTheNewest() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 0, false);
        CountDownLatch analyzing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        List<Image> analyzed = new CopyOnWriteArrayList<>();
        start(canvas, frame -> {
            analyzed.add(frame.getImage());
            if (analyzed.size() == 1) {
                analyzing.countDown();
                awaitQuietly(finish);
            }
        }, new FrameStream.Params());
        ImageReader reader = awaitReader(canvas);
        ShadowInjectableImageReader.offerImage(reader, FakeImage.yuv(640, 480));
        assertTrue(analyzing.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        FakeImage older = FakeImage.yuv(640, 480);
        FakeImage newest = FakeImage.yuv(640, 480);
        ShadowInjectableImageReader.offerImage(reader, older);
        ShadowInjectableImageReader.offerImage(reader, newest);

        assertTrue("an older frame goes while the analyzer is still busy", awaitClosed(older));
        assertFalse("the newest is kept for the analyzer", newest.isClosed());
        finish.countDown();
        for (long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
                analyzed.size() < 2 && System.nanoTime() < deadline; ) {
            Thread.sleep(5);
        }
        assertEquals(2, analyzed.size());
        assertSame("the newest is analyzed next", newest, analyzed.get(1));
        assertTrue("and let go once analyzed", awaitClosed(newest));
    }

    /** Ending the stream closes every reader it made, including one the camera never reached. */
    @Test
    public void closingClosesEveryReader() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 90, false);
        FrameStream stream = start(canvas, frame -> {}, new FrameStream.Params());
        awaitReader(canvas);
        canvas.askAgain(480, 360, 270, true);
        assertEquals(2, ShadowInjectableImageReader.openReaderCount());

        stream.close();

        assertTrue(canvas.detached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue("every reader is closed", awaitOpenReaders(0));
    }

    @Test
    public void paramsReportWhatWasAskedFor() {
        FrameStream.Params params = new FrameStream.Params();
        assertEquals("analysis follows the preview by default", null, params.getMaxSize());
        assertEquals(ImageFormat.YUV_420_888, params.getImageFormat());

        params.setMaxSize(new Size(320, 240)).setImageFormat(ImageFormat.PRIVATE);
        assertEquals(new Size(320, 240), params.getMaxSize());
        assertEquals(ImageFormat.PRIVATE, params.getImageFormat());
    }

    /**
     * A backend that reads frames itself hands them over with what they are, and the stream
     * starts on them without ever being asked for its surface. The frame goes back through the
     * backend's release once the analyzer returns, never earlier, and the stream closes nothing
     * of the camera's itself.
     */
    @Test
    public void framesHandedOverReachTheAnalyzerAndGoBackOnceItReturns() throws Exception {
        HandingCanvas canvas = new HandingCanvas();
        FrameCollector frames = new FrameCollector();
        Release release = new Release();
        AtomicReference<Boolean> releasedInside = new AtomicReference<>();
        start(canvas, frame -> {
            releasedInside.set(release.count() > 0);
            frames.onFrame(frame);
        }, new FrameStream.Params().setMaxSize(new Size(640, 480)));

        FrameStream.FrameSurfaceProvider provider = canvas.awaitProvider();
        assertEquals("the format a backend may hand over",
                ImageFormat.YUV_420_888, provider.getImageFormat());
        assertEquals("the cap the backend reads frames within",
                new Size(640, 480), provider.getMaxSize());
        FakeImage image = FakeImage.yuv(640, 480);
        provider.offerFrame(image, 90, true, release);

        FrameStream.Frame frame = frames.await(1);
        assertSame(image, frame.getImage());
        assertEquals(640, frame.getWidth());
        assertEquals(480, frame.getHeight());
        assertEquals("the rotation the backend reported", 90, frame.getRotationDegrees());
        assertTrue("and the lens", frame.isMirrored());
        assertTrue("the frame goes back once the analyzer returns", release.await(1));
        assertEquals("not while the analyzer has it", Boolean.FALSE, releasedInside.get());
        assertFalse("the camera's image is the backend's to close", image.isClosed());
        assertEquals("the surface was never asked for", 0,
                ShadowInjectableImageReader.openReaderCount());
    }

    /** As with frames from the surface, only the newest frame handed over waits. */
    @Test
    public void aFrameHandedOverIsReleasedUnreadWhenANewerOneArrives() throws Exception {
        HandingCanvas canvas = new HandingCanvas();
        FrameCollector frames = new FrameCollector();
        CountDownLatch analyzing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        start(canvas, frame -> {
            analyzing.countDown();
            awaitQuietly(finish);
            frames.onFrame(frame);
        }, new FrameStream.Params());
        FrameStream.FrameSurfaceProvider provider = canvas.awaitProvider();

        Release first = new Release();
        provider.offerFrame(FakeImage.yuv(320, 240), 0, false, first);
        assertTrue(analyzing.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        Release stale = new Release();
        FakeImage staleImage = FakeImage.yuv(320, 240);
        provider.offerFrame(staleImage, 0, false, stale);
        Release newest = new Release();
        FakeImage newestImage = FakeImage.yuv(320, 240);
        provider.offerFrame(newestImage, 0, false, newest);

        assertEquals("the stale frame goes back as soon as a newer one arrives",
                1, stale.count());
        finish.countDown();
        assertSame("the newest is analyzed next", newestImage, frames.await(2).getImage());
        assertTrue(first.await(1));
        assertTrue(newest.await(1));
        assertEquals("each frame goes back once", 1, stale.count());
    }

    /**
     * A frame handed over once the stream has ended goes straight back, and one still waiting
     * when the stream ends goes back with it, unread.
     */
    @Test
    public void framesHandedOverToAnEndedStreamGoStraightBack() throws Exception {
        HandingCanvas canvas = new HandingCanvas();
        FrameCollector frames = new FrameCollector();
        CountDownLatch analyzing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        FrameStream stream = start(canvas, frame -> {
            analyzing.countDown();
            awaitQuietly(finish);
            frames.onFrame(frame);
        }, new FrameStream.Params());
        FrameStream.FrameSurfaceProvider provider = canvas.awaitProvider();
        Release first = new Release();
        provider.offerFrame(FakeImage.yuv(320, 240), 0, false, first);
        assertTrue(analyzing.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        Release waiting = new Release();
        provider.offerFrame(FakeImage.yuv(320, 240), 0, false, waiting);

        Thread closer = new Thread(stream::close, "closer");
        closer.start();
        closer.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        finish.countDown();

        assertTrue("the frame being analyzed goes back once the analyzer returns",
                first.await(1));
        assertTrue("the backend is told the stream is going",
                canvas.detached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue("the frame still waiting goes back unread", waiting.await(1));
        Release late = new Release();
        provider.offerFrame(FakeImage.yuv(320, 240), 0, false, late);
        assertEquals("one handed over after the end goes straight back", 1, late.count());
        assertEquals("and neither is analyzed", 1, frames.count());
    }

    /**
     * Once the stream stops, a frame handed over goes straight back, even while the backend is
     * still letting go of the surface, which can take a while.
     */
    @Test
    public void aFrameHandedOverWhileTheBackendLetsGoGoesStraightBack() throws Exception {
        HandingCanvas canvas = new HandingCanvas();
        CountDownLatch letGo = new CountDownLatch(1);
        canvas.holdDetach = letGo;
        FrameCollector frames = new FrameCollector();
        FrameStream stream = start(canvas, frames, new FrameStream.Params());
        FrameStream.FrameSurfaceProvider provider = canvas.awaitProvider();
        Release first = new Release();
        provider.offerFrame(FakeImage.yuv(320, 240), 0, false, first);
        frames.await(1);
        assertTrue(first.await(1));

        stream.close();
        assertTrue("the backend is told the stream is going",
                canvas.detached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        Release during = new Release();
        provider.offerFrame(FakeImage.yuv(320, 240), 0, false, during);
        int released = during.count();
        letGo.countDown();

        assertEquals("a frame handed over while the backend lets go goes straight back",
                1, released);
        assertEquals("and is not analyzed", 1, frames.count());
    }

    /**
     * A backend that moves between the surface and reading frames itself, as CameraX does when
     * analysis takes over the stream for a recording and gives it back after, keeps the frames
     * coming from both, each labelled as its source said. The reader stays open while frames are
     * handed over, since the backend may ask for the surface again.
     */
    @Test
    public void theStreamTakesFramesFromItsSurfaceAndFromTheBackendInTurn() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 90, false);
        FrameCollector frames = new FrameCollector();
        start(canvas, frames, new FrameStream.Params());
        ImageReader reader = awaitReader(canvas);
        ShadowInjectableImageReader.offerImage(reader, FakeImage.yuv(640, 480));
        assertEquals(90, frames.await(1).getRotationDegrees());

        FrameStream.FrameSurfaceProvider provider =
                (FrameStream.FrameSurfaceProvider) canvas.provider.get();
        Release release = new Release();
        provider.offerFrame(FakeImage.yuv(480, 360), 270, true, release);
        FrameStream.Frame handed = frames.await(2);
        assertEquals(480, handed.getWidth());
        assertEquals(270, handed.getRotationDegrees());
        assertTrue(handed.isMirrored());
        assertTrue(release.await(1));
        assertEquals("the reader stays the backend's to go back to",
                1, ShadowInjectableImageReader.openReaderCount());

        ShadowInjectableImageReader.offerImage(reader, FakeImage.yuv(640, 480));
        FrameStream.Frame after = frames.await(3);
        assertEquals(640, after.getWidth());
        assertEquals(90, after.getRotationDegrees());
        assertFalse(after.isMirrored());
    }

    /** A backend that reads frames itself and never asks for the stream's surface. */
    private static final class HandingCanvas implements VideoRecorder.Canvas {
        /** The stream's provider, once attached. */
        private final AtomicReference<VideoRecorder.SurfaceProvider> mProvider =
                new AtomicReference<>();
        /** Counted down once the stream attaches. */
        private final CountDownLatch mAttached = new CountDownLatch(1);
        /** Counted down once the stream detaches. */
        final CountDownLatch detached = new CountDownLatch(1);
        /** Holds the detach until counted down, as a backend slow to let go does, or null. */
        volatile CountDownLatch holdDetach;

        @Override
        public void attachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
            mProvider.set(surfaceProvider);
            mAttached.countDown();
        }

        @Override
        public void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
            detached.countDown();
            CountDownLatch hold = holdDetach;
            if (hold != null) {
                awaitQuietly(hold);
            }
        }

        /** The provider the stream attached, which a frame stream's always is. */
        FrameStream.FrameSurfaceProvider awaitProvider() throws InterruptedException {
            assertTrue("the stream never attached",
                    mAttached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            return (FrameStream.FrameSurfaceProvider) mProvider.get();
        }
    }

    /** Counts how often a frame handed over is given back. */
    private static final class Release implements Runnable {
        /** How often it has run. */
        private int mCount;

        @Override
        public synchronized void run() {
            mCount++;
            notifyAll();
        }

        synchronized int count() {
            return mCount;
        }

        /** Waits until it has run this often, and says whether it did. */
        synchronized boolean await(int count) throws InterruptedException {
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
            while (mCount < count && System.currentTimeMillis() < deadline) {
                wait(Math.max(1, deadline - System.currentTimeMillis()));
            }
            return mCount >= count;
        }
    }

    /** Waits for the latch, carrying an interrupt through, as an analyzer busy in native code. */
    private static void awaitQuietly(CountDownLatch latch) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        boolean interrupted = false;
        while (latch.getCount() > 0 && System.nanoTime() < deadline) {
            try {
                latch.await(10, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Closed without waiting, as the main thread turns an effect off, the stream returns while
     * the analyzer is still reading a frame, well inside the time close() waits for it, and hands
     * the analyzer nothing more. The frame stays the analyzer's until it is done.
     */
    @Test
    public void closingWithoutWaitingReturnsWhileTheAnalyzerReadsAFrame() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 0, false);
        CountDownLatch analyzing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger read = new AtomicInteger();
        FrameStream stream = start(canvas, frame -> {
            read.incrementAndGet();
            analyzing.countDown();
            holdThroughInterrupts(finish);
        }, new FrameStream.Params());
        ImageReader reader = awaitReader(canvas);
        FakeImage image = FakeImage.yuv(640, 480);
        ShadowInjectableImageReader.offerImage(reader, image);
        assertTrue(analyzing.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        long start = System.nanoTime();
        stream.closeWithoutWaiting();
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertTrue("returned in " + took + " ms, waiting for nothing",
                took < CLOSED_AT_ONCE_MILLIS);
        assertEquals("while the analyzer still reads", 1, finish.getCount());
        assertFalse(stream.isAnalyzing());
        assertFalse("the frame is still the analyzer's", image.isClosed());
        assertTrue("the camera is told the surface is going",
                canvas.detaching.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        ShadowInjectableImageReader.offerImage(reader, FakeImage.yuv(640, 480));
        finish.countDown();
        assertTrue("the frame goes once the analyzer is done", awaitClosed(image));
        assertTrue("and the reader with it", awaitOpenReaders(0));
        assertEquals("no frame is handed over after closing", 1, read.get());
    }

    /** A closed stream stays closed: starting it again hands the analyzer nothing. */
    @Test
    public void aClosedStreamCannotBeStartedAgain() throws Exception {
        FakeCanvas canvas = new FakeCanvas(640, 480, 0, false);
        FrameStream stream = start(canvas, frame -> {}, new FrameStream.Params());
        awaitReader(canvas);
        stream.close();

        stream.start();

        assertFalse(stream.isAnalyzing());
    }

    /** Holds an analyzer until the latch opens, through the interrupt a close sends the pump. */
    private static void holdThroughInterrupts(CountDownLatch finish) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        boolean interrupted = false;
        while (finish.getCount() > 0 && System.nanoTime() < deadline) {
            try {
                finish.await(10, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private FrameStream start(VideoRecorder.Canvas canvas, FrameStream.Analyzer analyzer,
            FrameStream.Params params) {
        FrameStream stream = new FrameStream(canvas, null, params, analyzer);
        mStreams.add(stream);
        stream.start();
        return stream;
    }

    /** Waits for the pump to create the reader it polls, which it does off the main thread. */
    private static ImageReader awaitReader(FakeCanvas canvas) throws InterruptedException {
        assertTrue("the stream never attached a surface",
                canvas.attached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        ImageReader reader = awaitNonNull();
        assertNotNull("the stream never created an ImageReader", reader);
        return reader;
    }

    @Nullable
    private static ImageReader awaitNonNull() throws InterruptedException {
        for (long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
                System.nanoTime() < deadline; ) {
            ImageReader reader = ShadowInjectableImageReader.latestReader();
            if (reader != null) {
                return reader;
            }
            Thread.sleep(5);
        }
        return null;
    }

    /** Waits for the stream to close readers until this many are open. */
    private static boolean awaitOpenReaders(int count) throws InterruptedException {
        for (long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
                System.nanoTime() < deadline; ) {
            if (ShadowInjectableImageReader.openReaderCount() == count) {
                return true;
            }
            Thread.sleep(5);
        }
        return false;
    }

    private static boolean awaitClosed(FakeImage image) throws InterruptedException {
        for (long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
                System.nanoTime() < deadline; ) {
            if (image.isClosed()) {
                return true;
            }
            Thread.sleep(5);
        }
        return false;
    }
}
