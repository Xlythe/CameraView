package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.media.FakeImage;
import android.media.Image;
import android.media.ImageReader;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowRefusingCameraDevice;
import com.xlythe.view.camera.stream.VideoRecorder;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Two frame streams on a Camera2 camera at once, as text recognition and frame analysis are
 * (#455). A session has room for one stream, and the second used to take the first's place, so
 * the first was never asked for a surface again and gave up after ten seconds.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class,
        ShadowRefusingCameraDevice.class})
public class FrameStreamsTogetherTest {
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    /** Reads frames as text recognition does. */
    private Frames text;
    /** Reads frames as an app's analyzer does, at a cap. */
    private Frames analysis;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        ShadowRefusingCameraDevice.reset();
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        text = new Frames(null);
        analysis = new Frames(new Size(640, 480));
        module.open();
        FakeCamera2.idleMainLooper();
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        text.release();
        analysis.release();
    }

    /** Both share the session's one stream, and each is handed every frame the camera writes. */
    @Test
    public void twoFrameStreamsShareTheSessionsStream() {
        attach(text);
        attach(analysis);

        SharedFrames shared = sharedFrames();
        assertSame(shared, streamSession().getSurfaceProvider());
        assertEquals("the frames fit the analysis's cap", new Size(640, 480),
                shared.getMaxSize());
        ImageReader reader = ShadowInjectableImageReader.latestReader(ImageFormat.YUV_420_888);
        assertNotNull(reader);
        assertTrue(activeSession().getSurfaces().contains(reader.getSurface()));

        FakeImage frame = FakeImage.yuv(reader.getWidth(), reader.getHeight());
        ShadowInjectableImageReader.offerImage(reader, frame);
        idle(shared);

        assertEquals(1, text.offered.get());
        assertEquals(1, analysis.offered.get());
        text.releaseAll();
        analysis.releaseAll();
        assertTrue("given back once both let go", frame.isClosed());
    }

    /**
     * One let go leaves the other the shared frames, in the same session; the last let go takes
     * the stream out of the session, and the shared frames close.
     */
    @Test
    public void theLastStreamLetGoTakesTheSharedFramesWithIt() {
        attach(text);
        attach(analysis);
        SharedFrames shared = sharedFrames();
        Camera2Module.Session session = activeSession();

        AtomicBoolean textReleased = new AtomicBoolean();
        module.detachSurface(text, () -> textReleased.set(true));
        FakeCamera2.idleMainLooper();
        assertTrue("let go at once", textReleased.get());
        assertSame("the session goes on", session, activeSession());
        assertSame(shared, streamSession().getSurfaceProvider());

        AtomicBoolean analysisReleased = new AtomicBoolean();
        module.detachSurface(analysis, () -> analysisReleased.set(true));
        FakeCamera2.idleMainLooper();
        assertTrue(analysisReleased.get());
        assertFalse(activeSession() instanceof StreamSession);
        assertNull(ReflectionHelpers.getField(module, "mSharedFrames"));
        assertTrue("closed", ReflectionHelpers.<Boolean>getField(shared, "mClosed"));
    }

    /** A third joins the two. */
    @Test
    public void aThirdFrameStreamJoinsThem() {
        Frames faces = new Frames(new Size(480, 480));
        try {
            attach(text);
            attach(analysis);
            attach(faces);

            SharedFrames shared = sharedFrames();
            assertSame(shared, streamSession().getSurfaceProvider());
            assertEquals(new Size(480, 480), shared.getMaxSize());
        } finally {
            faces.release();
        }
    }

    /** A recording carries the shared frames, as it carries a stream of its own. */
    @Test
    public void aRecordingCarriesTheSharedFrames() {
        attach(text);
        attach(analysis);
        File video = new File(RuntimeEnvironment.getApplication().getCacheDir(), "shared.mp4");
        try {
            module.startRecording(video);
            FakeCamera2.idleMainLooper();

            Camera2Module.Session recording = activeSession();
            assertTrue(recording instanceof VideoSession);
            assertTrue(((VideoSession) recording).feedsStream(sharedFrames()));
        } finally {
            module.stopRecording();
            FakeCamera2.idleMainLooper();
            if (video.exists() && !video.delete()) {
                video.deleteOnExit();
            }
        }
    }

    /** A stream that is not frames, such as an encoder's, still takes the place of the one before. */
    @Test
    public void anEncodersStreamStillTakesThePlaceOfFrames() {
        Encoder encoder = new Encoder();
        try {
            attach(text);
            attach(encoder);

            assertSame(encoder, streamSession().getSurfaceProvider());
            assertNull(ReflectionHelpers.getField(module, "mSharedFrames"));
        } finally {
            encoder.release();
        }
    }

    /** Frame streams reading different formats can't share, and the later one takes the place. */
    @Test
    public void framesOfAnotherFormatAreNotShared() {
        Frames gpu = new Frames(null, ImageFormat.PRIVATE);
        try {
            attach(text);
            attach(gpu);

            assertSame(gpu, streamSession().getSurfaceProvider());
            assertNull(ReflectionHelpers.getField(module, "mSharedFrames"));
        } finally {
            gpu.release();
        }
    }

    private void attach(@NonNull VideoRecorder.SurfaceProvider stream) {
        module.attachSurface(stream);
        FakeCamera2.idleMainLooper();
        FakeCamera2.idleMainLooper();
    }

    @NonNull
    private SharedFrames sharedFrames() {
        SharedFrames shared = ReflectionHelpers.getField(module, "mSharedFrames");
        assertNotNull("the streams should share", shared);
        return shared;
    }

    @NonNull
    private StreamSession streamSession() {
        Camera2Module.Session session = activeSession();
        assertTrue("expected a stream session, found " + session,
                session instanceof StreamSession);
        return (StreamSession) session;
    }

    private Camera2Module.Session activeSession() {
        return ReflectionHelpers.getField(module, "mActiveSession");
    }

    /** Runs what the shared frames' own thread has been handed. */
    private static void idle(@NonNull SharedFrames shared) {
        HandlerThread thread = ReflectionHelpers.getField(shared, "mThread");
        shadowOf(thread.getLooper()).idle();
    }

    /** A frame stream, which keeps every frame handed to it until a test lets it go. */
    private static final class Frames implements FrameStream.FrameSurfaceProvider {
        /** Its own surface, for a camera that fills it directly. */
        private final SurfaceTexture texture = new SurfaceTexture(0);
        private final Surface surface = new Surface(texture);
        @Nullable private final Size mMaxSize;
        private final int mImageFormat;
        /** How many frames it was handed. */
        final AtomicInteger offered = new AtomicInteger();
        /** Gives back the frames it holds. */
        private final List<Runnable> mHeld = new ArrayList<>();

        Frames(@Nullable Size maxSize) {
            this(maxSize, ImageFormat.YUV_420_888);
        }

        Frames(@Nullable Size maxSize, int imageFormat) {
            mMaxSize = maxSize;
            mImageFormat = imageFormat;
        }

        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            return surface;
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
            offered.incrementAndGet();
            mHeld.add(release);
        }

        synchronized void releaseAll() {
            for (Runnable release : mHeld) {
                release.run();
            }
            mHeld.clear();
        }

        void release() {
            releaseAll();
            surface.release();
            texture.release();
        }
    }

    /** An encoder's stream, which fills a surface of its own. */
    private static final class Encoder implements VideoRecorder.SurfaceProvider {
        private final SurfaceTexture texture = new SurfaceTexture(0);
        private final Surface surface = new Surface(texture);

        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            return surface;
        }

        void release() {
            surface.release();
            texture.release();
        }
    }
}
