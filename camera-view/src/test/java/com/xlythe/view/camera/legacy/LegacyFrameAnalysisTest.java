package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.media.FakeImage;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Size;
import android.view.Surface;

import com.xlythe.view.camera.CameraReadings;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.util.ReflectionHelpers;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import androidx.annotation.NonNull;

/**
 * An app's frame analysis on the old camera API, through {@link CameraView#startFrameAnalysis}:
 * the preview callback's NV21 frames are written into the stream's reader, which hands them to
 * the analyzer turned and mirrored as the camera's are. Robolectric has no ImageWriter, so a
 * writer that hands each filled image to the stream's reader stands in for it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = {ShadowAvailableTextureView.class, ShadowInjectableImageReader.class})
public class LegacyFrameAnalysisTest {
    private static final long TIMEOUT_MILLIS = 5_000;

    /** The luma of every pixel in the frames handed to the callback. */
    private static final byte LUMA = 81;
    /** The blue difference of every pixel in them. */
    private static final byte U = 90;
    /** The red difference of every pixel in them. */
    private static final byte V = (byte) 240;

    private CameraView cameraView;

    /** The writers the feed used, kept to put back. */
    private Object writers;

    /** The SDK level the test runs at, put back after a test that pretends to be older. */
    private int sdk;

    /** Writers the feed made, and closed, in this test. */
    private final AtomicInteger made = new AtomicInteger();
    private final AtomicInteger closed = new AtomicInteger();

    /** What the analyzer saw. */
    private final BlockingQueue<Seen> seen = new LinkedBlockingQueue<>();

    /** One frame as the analyzer saw it, read while it was valid. */
    private static final class Seen {
        final int width;
        final int height;
        final int rotationDegrees;
        final boolean mirrored;
        final byte luma;
        final byte u;
        final byte v;
        final long timestampNanos;
        final boolean hasImage;
        /** What asking for the frame's image threw, or null. */
        final RuntimeException imageError;
        /** The frame's place among the camera's frames, as camera-compose reads it. */
        final long sequence;
        /** What the camera read as it captured the frame, as camera-compose reads it. */
        final CameraReadings readings;

        Seen(FrameStream.Frame frame) {
            FrameStream.Plane[] planes = frame.getPlanes();
            width = frame.getWidth();
            height = frame.getHeight();
            rotationDegrees = frame.getRotationDegrees();
            mirrored = frame.isMirrored();
            luma = planes[0].getBuffer().get(planes[0].getRowStride() * (height - 1) + width - 1);
            u = planes[1].getBuffer().get(0);
            v = planes[2].getBuffer().get(0);
            timestampNanos = frame.getTimestamp();
            hasImage = frame.hasImage();
            RuntimeException error = null;
            try {
                frame.getImage();
            } catch (RuntimeException thrown) {
                error = thrown;
            }
            imageError = error;
            sequence = frame.getSequenceForLibrary();
            readings = frame.getReadingsForLibrary();
        }
    }

    @Before
    public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        writers = LegacyFrameFeed.sWriters;
        LegacyFrameFeed.sWriters = (LegacyFrameFeed.Writers) this::writerFor;
        sdk = Build.VERSION.SDK_INT;
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
    }

    @After
    public void tearDown() {
        if (cameraView != null) {
            cameraView.stopFrameAnalysis();
            cameraView.close();
            idle();
        }
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", sdk);
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
        LegacyFrameFeed.sWriters = writers;
    }

    /** The back camera's frames reach an app's analyzer, scaled to its bound, saying their turn. */
    @Test
    @Config(minSdk = 23)
    public void theBackCamerasFramesReachTheAnalyzer() throws InterruptedException {
        openCamera(Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        Camera.Size preview = ReflectionHelpers.getField(module(), "mPreviewSize");
        Size bound = new Size(preview.width / 2, preview.width / 2);
        long before = SystemClock.elapsedRealtimeNanos();
        Camera.Size size = startAnalysis(new FrameStream.Params().setMaxSize(bound));

        Seen frame = nextFrame(size);
        Size fitted = LegacyFrameFeed.fitted(size.width, size.height, bound);
        assertTrue("scaled down", fitted.getWidth() < size.width);
        assertEquals("the largest of the preview's shape within the bound",
                fitted.getWidth(), frame.width);
        assertEquals(fitted.getHeight(), frame.height);
        assertEquals(90, frame.rotationDegrees);
        assertFalse(frame.mirrored);
        assertEquals(LUMA, frame.luma);
        assertEquals(U, frame.u);
        assertEquals(V, frame.v);
        assertTrue("stamped as it came", frame.timestampNanos >= before);
        assertTrue("written into an image", frame.hasImage);
        assertNull(frame.imageError);
        assertNull("the old API says nothing of a frame's exposure", frame.readings);
        assertTrue("counted as it came", frame.sequence >= 0);
        // The callback stamps a frame as it comes, which Robolectric's clock does only as it moves.
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(33));
        assertTrue("each frame after the last", nextFrame(size).sequence > frame.sequence);
    }

    /**
     * Below API 23 there's no ImageWriter, and the frames come as their planes, scaled to the
     * bound the same way. Asking one for an image says to read its planes.
     */
    @Test
    @Config(minSdk = 23)
    public void belowApi23FramesComeAsPlanes() throws InterruptedException {
        openCamera(Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        Camera.Size preview = ReflectionHelpers.getField(module(), "mPreviewSize");
        Size bound = new Size(preview.width / 2, preview.width / 2);
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 22);
        long before = SystemClock.elapsedRealtimeNanos();
        Camera.Size size = startAnalysis(new FrameStream.Params().setMaxSize(bound));

        Seen frame = nextFrame(size);
        Size fitted = LegacyFrameFeed.fitted(size.width, size.height, bound);
        assertEquals(fitted.getWidth(), frame.width);
        assertEquals(fitted.getHeight(), frame.height);
        assertEquals(90, frame.rotationDegrees);
        assertFalse(frame.mirrored);
        assertEquals(LUMA, frame.luma);
        assertEquals(U, frame.u);
        assertEquals(V, frame.v);
        assertTrue("stamped as it came", frame.timestampNanos >= before);
        assertFalse("no image behind it", frame.hasImage);
        assertTrue(frame.imageError instanceof IllegalStateException);
        assertEquals("no writer was made", 0, made.get());
    }

    /**
     * Below API 19 there's no ImageReader either, and the stream takes the planes the feed hands
     * over without one: at the preview's own size, as a bound needs API 21.
     */
    @Test
    @Config(minSdk = 23)
    public void belowApi19FramesComeAsPlanesWithoutAReader() throws InterruptedException {
        openCamera(Camera.CameraInfo.CAMERA_FACING_FRONT, 270);
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 18);
        int readers = ShadowInjectableImageReader.openReaderCount();
        Camera.Size size = startAnalysis(new FrameStream.Params());

        Seen frame = nextFrame(size);
        assertEquals(size.width, frame.width);
        assertEquals(size.height, frame.height);
        assertTrue(frame.mirrored);
        assertEquals(LUMA, frame.luma);
        assertEquals(U, frame.u);
        assertEquals(V, frame.v);
        assertFalse(frame.hasImage);
        assertEquals("no reader was made", readers, ShadowInjectableImageReader.openReaderCount());

        cameraView.stopFrameAnalysis();
        await("the feed is gone", () -> feeds().isEmpty());
    }

    /**
     * Below API 23 a frame within the bound is handed over as planes over the camera's own
     * buffer, which goes back to the camera only once the analyzer is done with it.
     */
    @Test
    @Config(minSdk = 23)
    public void belowApi23PlanesGoBackToTheCameraOnceRead() throws InterruptedException {
        openCamera(Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 22);
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        Camera.Size size = startBlockingAnalysis(new FrameStream.Params(), reading, done);
        byte[] held = nv21(size.width, size.height);
        try {
            previewCallback().onPreviewFrame(held, camera());
            await("the analyzer has the frame", () -> reading.getCount() == 0);
            idle();
            assertFalse("kept from the camera while read", givenBack(held));
        } finally {
            done.countDown();
        }
        await("the buffer went back to the camera", () -> givenBack(held));
    }

    /**
     * Below API 23 a frame scaled to the bound is handed over as a copy, so the camera's buffer
     * goes back at once, while the analyzer still reads the copy.
     */
    @Test
    @Config(minSdk = 23)
    public void belowApi23ScaledFramesGoBackToTheCameraAtOnce() throws InterruptedException {
        openCamera(Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        Camera.Size preview = ReflectionHelpers.getField(module(), "mPreviewSize");
        Size bound = new Size(preview.width / 2, preview.width / 2);
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 22);
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        Camera.Size size = startBlockingAnalysis(
                new FrameStream.Params().setMaxSize(bound), reading, done);
        byte[] held = nv21(size.width, size.height);
        try {
            previewCallback().onPreviewFrame(held, camera());
            await("the analyzer has the frame", () -> reading.getCount() == 0);
            await("the buffer went back to the camera", () -> givenBack(held));
        } finally {
            done.countDown();
        }
    }

    /** The front camera's frames say they're mirrored, as its preview is, and their turn. */
    @Test
    @Config(minSdk = 23)
    public void theFrontCamerasFramesAreMirrored() throws InterruptedException {
        openCamera(Camera.CameraInfo.CAMERA_FACING_FRONT, 270);
        Camera.Size size = startAnalysis(new FrameStream.Params());

        Seen frame = nextFrame(size);
        assertEquals(size.width, frame.width);
        assertEquals(size.height, frame.height);
        // Robolectric's camera writes the display orientation it is given back into the camera's
        // info, so a front camera's sensor orientation reads as what the preview was turned by.
        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(0, info);
        assertEquals("the turn the camera reports", info.orientation, frame.rotationDegrees);
        assertTrue(frame.mirrored);
    }

    /**
     * Stopping lets the stream close its reader once the feed stops writing, and the preview
     * callback goes with it.
     */
    @Test
    @Config(minSdk = 23)
    public void stoppingLetsTheSurfaceGo() throws InterruptedException {
        openCamera(Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        Camera.Size size = startAnalysis(new FrameStream.Params());
        assertNotNull(nextFrame(size));

        cameraView.stopFrameAnalysis();

        await("the feed let go of its writer", () -> closed.get() == made.get());
        await("the feed is gone", () -> feeds().isEmpty());
    }

    /** Frames only for the GPU are a format the callback's bytes can't be written in as. */
    @Test
    @Config(minSdk = 23)
    public void framesForTheGpuAloneAreRefused() {
        openCamera(Camera.CameraInfo.CAMERA_FACING_BACK, 90);

        assertFalse(cameraView.startFrameAnalysis(frame -> {},
                new FrameStream.Params().setImageFormat(ImageFormat.PRIVATE)));
        assertTrue("nothing was fed", feeds().isEmpty());
    }

    private void openCamera(int facing, int orientation) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = orientation;
        info.canDisableShutterSound = true;
        ShadowCamera.clearCameraInfo();
        ShadowCamera.addCameraInfo(0, info);
        cameraView = new CameraView(RuntimeEnvironment.getApplication());
        cameraView.onFinishInflate();
        cameraView.layout(0, 0, 1080, 1920);
        if (facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        }
        cameraView.open();
        idle();
        assertTrue(cameraView.isOpen());
    }

    /** Starts analysis, waits for the feed to reach the camera, and says the preview's size. */
    private Camera.Size startAnalysis(FrameStream.Params params) throws InterruptedException {
        assertTrue(cameraView.startFrameAnalysis(seenFrame -> seen.add(new Seen(seenFrame)), params));
        await("the stream reached the camera", () -> feeds().size() == 1);
        return ReflectionHelpers.getField(module(), "mPreviewSize");
    }

    /**
     * Starts analysis with an analyzer that counts {@code reading} down as a frame comes and
     * holds it until {@code done}, and says the preview's size.
     */
    private Camera.Size startBlockingAnalysis(FrameStream.Params params, CountDownLatch reading,
            CountDownLatch done) throws InterruptedException {
        assertTrue(cameraView.startFrameAnalysis(frame -> {
            reading.countDown();
            try {
                done.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, params));
        await("the stream reached the camera", () -> feeds().size() == 1);
        return ReflectionHelpers.getField(module(), "mPreviewSize");
    }

    /** Whether {@code buffer} itself has been given to the camera to write a frame into. */
    private boolean givenBack(byte[] buffer) {
        for (byte[] added : Shadows.shadowOf(camera()).getAddedCallbackBuffers()) {
            if (added == buffer) {
                return true;
            }
        }
        return false;
    }

    /** Hands the callback preview frames until the analyzer has seen one, and returns it. */
    private Seen nextFrame(Camera.Size size) throws InterruptedException {
        Camera.PreviewCallback callback = previewCallback();
        assertNotNull("the preview callback is on", callback);
        byte[] nv21 = nv21(size.width, size.height);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MILLIS);
        while (System.nanoTime() < deadline) {
            callback.onPreviewFrame(nv21, camera());
            idle();
            Seen frame = seen.poll(20, TimeUnit.MILLISECONDS);
            if (frame != null) {
                return frame;
            }
        }
        throw new AssertionError("no frame reached the analyzer");
    }

    /** A frame of one colour in NV21: the luma, then V and U for each pair of pixels. */
    private static byte[] nv21(int width, int height) {
        byte[] frame = new byte[width * height * 3 / 2];
        for (int i = 0; i < width * height; i++) {
            frame[i] = LUMA;
        }
        for (int i = width * height; i < frame.length; i += 2) {
            frame[i] = V;
            frame[i + 1] = U;
        }
        return frame;
    }

    /** A writer into the stream's newest reader, as an ImageWriter on its surface would be. */
    @NonNull
    private LegacyFrameFeed.Writer writerFor(@NonNull Surface surface) {
        made.incrementAndGet();
        ImageReader reader = ShadowInjectableImageReader.latestReader(ImageFormat.YUV_420_888);
        assertNotNull("the stream made a reader for the surface", reader);
        return new LegacyFrameFeed.Writer() {
            @NonNull
            @Override
            public Image dequeueInputImage() {
                // Padded rows and interleaved chroma, as a camera's buffers are laid out.
                return FakeImage.yuv420(reader.getWidth(), reader.getHeight(), 16, 2);
            }

            @Override
            public void queueInputImage(@NonNull Image image) {
                ShadowInjectableImageReader.offerImage(reader, image);
            }

            @Override
            public void close() {
                closed.incrementAndGet();
            }
        };
    }

    private LegacyCameraModule module() {
        return ReflectionHelpers.getField(cameraView, "mCameraModule");
    }

    private Camera camera() {
        return ReflectionHelpers.getField(module(), "mCamera");
    }

    private Map<?, ?> feeds() {
        return ReflectionHelpers.getField(module(), "mFrameFeeds");
    }

    private Camera.PreviewCallback previewCallback() {
        return ReflectionHelpers.getField(Shadows.shadowOf(camera()), "previewCallback");
    }

    /**
     * Runs the main thread's queue, and waits for {@code done}, from the stream's threads, on
     * the wall clock: Robolectric's stands still.
     */
    private static void await(String what, BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MILLIS);
        while (!done.getAsBoolean()) {
            assertTrue(what, System.nanoTime() < deadline);
            idle();
            Thread.sleep(5);
        }
    }

    private static void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
}
