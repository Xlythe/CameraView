package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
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
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPausedAsyncTask;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * A 1:1 picture through CameraView, on the Camera2 backend: taken at 4:3 and handed over as its
 * centre square, alone or in a burst.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class CameraViewSquareTest {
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

    @Test
    public void aPictureArrivesAsItsCentreSquare() throws Exception {
        cameraView.setAspectRatio(CameraView.AspectRatio.RATIO_1_1);
        open();

        cameraView.takePicture(new File(directory, "square.jpg"));
        idle();
        deliver(640, 480);
        awaitUntil(() -> !captured.isEmpty());

        assertSquare(captured.get(0), 480);
    }

    /** Without 1:1 the picture keeps its shape, as before. */
    @Test
    public void otherRatiosAreNotCropped() throws Exception {
        cameraView.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        open();

        cameraView.takePicture(new File(directory, "four-by-three.jpg"));
        idle();
        deliver(640, 480);
        awaitUntil(() -> !captured.isEmpty());

        BitmapFactory.Options bounds = bounds(captured.get(0));
        assertEquals(640, bounds.outWidth);
        assertEquals(480, bounds.outHeight);
    }

    /** A burst's pictures are squared too, and its end waits for the last of them. */
    @Test
    public void aBurstsPicturesArriveSquare() throws Exception {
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
        for (File picture : burst) {
            assertSquare(picture, 480);
        }
    }

    private void assertSquare(File picture, int side) {
        BitmapFactory.Options bounds = bounds(picture);
        assertEquals(side, bounds.outWidth);
        assertEquals(side, bounds.outHeight);
    }

    private static BitmapFactory.Options bounds(File picture) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(picture.getPath(), bounds);
        return bounds;
    }

    /** Hands the camera a real JPEG for the picture it asked for. */
    private static void deliver(int width, int height) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.GRAY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
        ImageReader reader = ShadowInjectableImageReader.latestReader();
        assertNotNull("the picture session should have made a reader", reader);
        ShadowInjectableImageReader.offerImage(reader,
                FakeImage.jpeg(width, height, out.toByteArray()));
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
