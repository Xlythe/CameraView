package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CaptureRequest;
import android.media.FakeImage;
import android.media.ImageReader;
import android.view.Surface;

import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowRefusingCameraDevice;
import com.xlythe.view.camera.stream.VideoRecorder;
import com.xlythe.view.camera.v2.Camera2Module;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPausedAsyncTask;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A frame stream that comes while a picture is being taken, as detections' stream can arrive just
 * after a picture was asked for, waits for the picture: on camera2 it rebuilds the session, and
 * CameraX rebinds, either of which cut the picture short.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class,
        ShadowRefusingCameraDevice.class})
public class StreamAfterPictureTest {
    /** Stands in for encoded JPEG bytes; nothing in the path parses them. */
    private static final byte[] JPEG_BYTES =
            "a-picture-before-a-stream".getBytes(StandardCharsets.US_ASCII);

    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    private File output;
    private Stream stream;
    private final AtomicReference<File> captured = new AtomicReference<>();
    private final AtomicBoolean failed = new AtomicBoolean();

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        ShadowRefusingCameraDevice.reset();
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @Override public void onImageCaptured(File file) { captured.set(file); }
            @Override public void onFailure() { failed.set(true); }
        });
        // The picture is saved on AsyncTask's pool. Run it inline, so a capture finishes within
        // the test rather than on a thread nothing waits for.
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "before-a-stream.jpg");
        stream = new Stream();
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        stream.release();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    @Test
    public void aStreamThatComesAsAPictureIsTakenWaitsForIt() {
        module.open();
        FakeCamera2.idleMainLooper();

        ((ICameraModule) module).requestPicture(output);
        module.getCanvas().attachSurface(stream);
        FakeCamera2.idleMainLooper();
        assertEquals("the stream waits for the picture", 0, stream.asked.get());

        offerThePicture();
        assertFalse("the picture should not have been cut short", failed.get());
        assertEquals(output, captured.get());
        FakeCamera2.idleMainLooper();
        assertTrue("then the stream joins", stream.asked.get() > 0);
        assertTrue(targetsTheStream());
    }

    /**
     * A stream let go on the main thread, as a frame stream closed there is, rebuilds the session
     * at once, and a picture asked for next waits for that session. Going doesn't wait for a
     * picture: the stream's frames would back up in the camera, and the picture behind them.
     */
    @Test
    public void aPictureAskedForAsAStreamGoesWaitsForTheSessionWithoutIt() {
        module.open();
        FakeCamera2.idleMainLooper();
        ((ICameraModule) module).attachSurface(stream);
        FakeCamera2.idleMainLooper();
        assertTrue(targetsTheStream());

        module.getCanvas().detachSurface(stream);
        ((ICameraModule) module).requestPicture(output);
        FakeCamera2.idleMainLooper();
        offerThePicture();

        assertFalse("the picture should not have been refused", failed.get());
        assertEquals(output, captured.get());
        assertFalse("taken without the stream", targetsTheStream());
    }

    /** A picture never reported holds a stream back only so long. */
    @Test
    public void aPictureNeverReportedHoldsTheStreamOnlySoLong() {
        module.open();
        FakeCamera2.idleMainLooper();

        ((ICameraModule) module).requestPicture(output);
        module.getCanvas().attachSurface(stream);
        FakeCamera2.idleMainLooper();
        assertEquals(0, stream.asked.get());

        ShadowLooper.idleMainLooper(6, TimeUnit.SECONDS);
        FakeCamera2.idleMainLooper();
        assertTrue("the stream joins in the end", stream.asked.get() > 0);
    }

    /** Writes the picture the still's reader is waiting for. */
    private void offerThePicture() {
        ImageReader jpeg = ShadowInjectableImageReader.latestReader(ImageFormat.JPEG);
        assertNotNull("the still is written by a reader of its own", jpeg);
        ShadowInjectableImageReader.offerImage(jpeg, FakeImage.jpeg(1920, 1080, JPEG_BYTES));
        FakeCamera2.idleMainLooper();
        FakeCamera2.idleMainLooper();
    }

    /** Whether the camera's repeating request fills the stream. */
    private boolean targetsTheStream() {
        CaptureRequest request = ShadowCallbackCameraCaptureSession.getLastRepeatingRequest();
        if (request == null) {
            return false;
        }
        try {
            Method containsTarget = CaptureRequest.class.getMethod("containsTarget", Surface.class);
            return (Boolean) containsTarget.invoke(request, stream.surface);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    /** A stream that hands the camera one surface, however often it is asked. */
    private static final class Stream implements VideoRecorder.SurfaceProvider {
        /** What the stream's frames would be written into. */
        private final SurfaceTexture texture = new SurfaceTexture(0);
        /** The surface handed to the camera. */
        final Surface surface = new Surface(texture);
        /** How many times the camera asked for it. */
        final AtomicInteger asked = new AtomicInteger();

        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            asked.incrementAndGet();
            return surface;
        }

        void release() {
            surface.release();
            texture.release();
        }
    }
}
