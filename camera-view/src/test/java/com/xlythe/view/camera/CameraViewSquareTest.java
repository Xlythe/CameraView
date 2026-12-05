package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.media.FakeImage;
import android.media.ImageReader;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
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
import java.util.ArrayList;
import java.util.List;

/**
 * A 1:1 picture through CameraView, on the Camera2 backend: taken at 4:3, as the square is cropped
 * from, and handed over once the crop has run, alone or in a burst.
 *
 * <p>Robolectric's native graphics can't run beside its camera shadows, so the crop itself, which
 * needs real JPEGs, is proven by {@link SquareCropTest} and the device test. Here the shadows'
 * pictures can't be decoded, so the crop leaves them as they are, and what is checked is that
 * each still arrives, in order, and a burst's end waits for its last.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
public class CameraViewSquareTest {
    /** The smallest JPEG that Exif can be written into. */
    private static final byte[] JPEG = {
            (byte) 0xFF, (byte) 0xD8, // SOI
            (byte) 0xFF, (byte) 0xD9, // EOI
    };

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private File directory;
    private final List<File> captured = new ArrayList<>();

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.setImageConfirmationEnabled(false);
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @Override public void onImageCaptured(File file) { captured.add(file); }
            @Override public void onFailure() {}
        });
        directory = new File(context.getCacheDir(), "square");
        assertTrue(directory.isDirectory() || directory.mkdirs());
    }

    @After
    public void tearDown() {
        cameraView.close();
        ShadowLooper.idleMainLooper();
        cameraView.release();
    }

    /** The camera is asked for a 4:3 still, and the picture arrives once the crop has run. */
    @Test
    public void aPictureIsTakenAtFourByThreeAndArrivesAfterTheCrop() throws Exception {
        cameraView.setAspectRatio(CameraView.AspectRatio.RATIO_1_1);
        open();

        File file = new File(directory, "square.jpg");
        cameraView.takePicture(file);
        idle();
        ImageReader reader = ShadowInjectableImageReader.latestReader();
        assertNotNull(reader);
        assertEquals("a square is cropped from a 4:3 still", 4f / 3,
                (float) reader.getWidth() / reader.getHeight(), 0.01f);
        deliver(reader.getWidth(), reader.getHeight());
        awaitUntil(() -> !captured.isEmpty());

        assertEquals(file, captured.get(0));
        assertTrue(file.isFile());
    }

    /** A burst's pictures go through the crop too, and its end waits for the last of them. */
    @Test
    public void aBurstsPicturesArriveBeforeItsEnd() throws Exception {
        cameraView.setAspectRatio(CameraView.AspectRatio.RATIO_1_1);
        open();
        List<File> burst = new ArrayList<>();
        int[] finished = {-1};
        cameraView.startBurst(directory, 2, new CameraView.OnBurstListener() {
            @Override public void onBurstImageCaptured(@NonNull File file) { burst.add(file); }
            @Override public void onBurstFinished(int count) { finished[0] = count; }
        });
        idle();
        deliver(640, 480);
        deliver(640, 480);
        awaitUntil(() -> finished[0] >= 0);

        assertEquals(2, finished[0]);
        assertEquals("every picture before the end", 2, burst.size());
    }

    /** Hands the camera a JPEG's bytes for the picture it asked for. */
    private static void deliver(int width, int height) {
        ImageReader reader = ShadowInjectableImageReader.latestReader();
        assertNotNull("the picture session should have made a reader", reader);
        ShadowInjectableImageReader.offerImage(reader, FakeImage.jpeg(width, height, JPEG));
        idle();
        idle();
    }

    /** Runs the main looper until a condition holds, since the crop runs on its own thread. */
    private static void awaitUntil(java.util.function.BooleanSupplier done)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (!done.getAsBoolean() && System.currentTimeMillis() < deadline) {
            idle();
            Thread.sleep(10);
        }
        assertTrue("never happened", done.getAsBoolean());
    }

    private void open() {
        cameraView.open();
        idle();
        assertTrue("the camera should be open", cameraView.isOpen());
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
    }
}
