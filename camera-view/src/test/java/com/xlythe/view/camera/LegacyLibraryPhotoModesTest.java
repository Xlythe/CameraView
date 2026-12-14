package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowJpegCamera;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPausedAsyncTask;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The library's own photo modes on the old camera API, which has none of its own and draws no
 * frames: night is a burst of pictures one after another, merged into one; face retouch and
 * background blur are done to the picture as it is saved.
 *
 * <p>A recording stand-in does the merging and processing, which {@link StackedFrames},
 * {@link ToneMapping}, {@link SkinSmoothing} and {@link StillBlur} test on their own.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {ShadowAvailableTextureView.class, ShadowJpegCamera.class})
public class LegacyLibraryPhotoModesTest {
    private Context context;
    private TestCameraView cameraView;
    private RecordingProcessor processor;
    private final List<File> captured = new ArrayList<>();
    private int failures;
    private int shutters;

    /** Supplies the SurfaceTexture a TextureView never produces without a hardware layer. */
    private static class TestCameraView extends CameraView {
        /** What the preview is drawn into. */
        private final SurfaceTexture mSurfaceTexture = new SurfaceTexture(0);

        TestCameraView(Context context) {
            super(context);
        }

        @Override
        public SurfaceTexture getSurfaceTexture() {
            return mSurfaceTexture;
        }

        void release() {
            mSurfaceTexture.release();
        }
    }

    /** Records what it is asked to do, and writes the first frame as the result. */
    private static final class RecordingProcessor extends PhotoModeProcessor {
        /** How many frames each merge was given. */
        final List<Integer> merged = Collections.synchronizedList(new ArrayList<>());
        /** The mode of each picture processed alone. */
        final List<Integer> processed = Collections.synchronizedList(new ArrayList<>());

        RecordingProcessor() {
            super(upright -> Collections.emptyList());
        }

        @Override
        boolean merge(@NonNull List<File> frames, @NonNull File destination, int photoMode,
                int quality) {
            merged.add(frames.size());
            try {
                Files.copy(frames.get(0).toPath(), destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        @Override
        boolean process(@NonNull File picture, int photoMode, int quality) {
            processed.add(photoMode);
            return true;
        }
    }

    @Before
    public void setUp() {
        ShadowJpegCamera.reset();
        processor = new RecordingProcessor();
        ICameraModule.setPhotoModeProcessorForTesting(processor);
        MlKitForTests.bringUp();
        context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(0, info);
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = new TestCameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        cameraView.setShutterSoundEnabled(false);
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @Override public void onImageCaptured(File file) { captured.add(file); }
            @Override public void onFailure() { failures++; }
            @Override public void onShutter() { shutters++; }
        });
    }

    @After
    public void tearDown() {
        ICameraModule.setPhotoModeProcessorForTesting(null);
        cameraView.close();
        idle();
        cameraView.release();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
        MlKitForTests.takeDown();
    }

    /** Every mode is offered, though the old API has none of its own. */
    @Test
    public void everyModeIsOffered() {
        cameraView.open();
        idle();
        assertEquals(6, cameraView.getSupportedPhotoModes().size());
    }

    /** Night takes six pictures one after another, and reports one, with one shutter. */
    @Test
    public void nightIsABurstMergedIntoOnePicture() throws Exception {
        cameraView.open();
        idle();
        cameraView.setPhotoMode(CameraView.PhotoMode.NIGHT);
        File picture = new File(context.getCacheDir(), "legacy-night.jpg");

        cameraView.takePicture(picture);
        awaitPicture();

        assertEquals(PhotoModeProcessor.NIGHT_FRAMES, ShadowJpegCamera.getPicturesTaken());
        assertEquals(Collections.singletonList(PhotoModeProcessor.NIGHT_FRAMES), processor.merged);
        assertEquals(Collections.singletonList(picture), captured);
        assertEquals(1, shutters);
        assertEquals(0, failures);
    }

    /** Face retouch and background blur take one picture each and process it. */
    @Test
    public void retouchAndBlurProcessOnePicture() throws Exception {
        cameraView.open();
        idle();
        cameraView.setPhotoMode(CameraView.PhotoMode.FACE_RETOUCH);
        cameraView.takePicture(new File(context.getCacheDir(), "legacy-retouch.jpg"));
        awaitPicture();
        cameraView.setPhotoMode(CameraView.PhotoMode.BACKGROUND_BLUR);
        cameraView.takePicture(new File(context.getCacheDir(), "legacy-blur.jpg"));
        awaitPictures(2);

        assertEquals(2, ShadowJpegCamera.getPicturesTaken());
        assertEquals(List.of(CameraView.PhotoMode.FACE_RETOUCH,
                CameraView.PhotoMode.BACKGROUND_BLUR), processor.processed);
        assertTrue(processor.merged.isEmpty());
        assertTrue("the old API draws frames from API 21", cameraView.isFrameEffectSupported());
    }

    /** A mode keeps the old API's flash off, and gives it back once the mode is off. */
    @Test
    public void aModeKeepsTheFlashOff() {
        cameraView.open();
        idle();
        Camera camera = ShadowJpegCamera.getLastCamera();
        Camera.Parameters parameters = camera.getParameters();
        parameters.set("flash-mode-values", "off,auto,on,torch");
        camera.setParameters(parameters);
        cameraView.setFlash(CameraView.Flash.ON);
        assertEquals(Camera.Parameters.FLASH_MODE_ON, flashMode());

        cameraView.setPhotoMode(CameraView.PhotoMode.FACE_RETOUCH);
        assertEquals(Camera.Parameters.FLASH_MODE_OFF, flashMode());

        cameraView.setPhotoMode(CameraView.PhotoMode.NONE);
        assertEquals(Camera.Parameters.FLASH_MODE_ON, flashMode());
    }

    /** The flash mode the open camera was last given. */
    private static String flashMode() {
        return ShadowJpegCamera.getLastCamera().getParameters().getFlashMode();
    }

    private void awaitPicture() throws Exception {
        awaitPictures(captured.size() + 1);
    }

    /** Runs the camera and the processing until this many pictures are reported. */
    private void awaitPictures(int count) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        while (captured.size() < count && failures == 0
                && System.currentTimeMillis() < deadline) {
            idle();
            ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
            ICameraModule.awaitPhotoModeProcessing();
            idle();
        }
        assertEquals("pictures reported", count, captured.size());
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
