package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Looper;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowSlowPictureCamera;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowPausedAsyncTask;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An old-API picture whose shutter has fired, when the camera closes before its JPEG arrives.
 * Released, the camera would never deliver it, so it is kept until it does; a picture whose
 * shutter has not fired fails at once.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowAvailableTextureView.class,
        ShadowSlowPictureCamera.class})
public class LegacyFinishPictureAfterCloseTest {
    /** The smallest JPEG the saver takes. */
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};

    private TestCameraView cameraView;
    private LegacyCameraModule module;
    private File output;
    private final AtomicReference<File> captured = new AtomicReference<>();
    private final AtomicInteger failures = new AtomicInteger();

    /** A view whose preview texture is one the test owns. */
    private static class TestCameraView extends CameraView {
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

    @Before
    public void setUp() {
        ShadowSlowPictureCamera.reset();
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(0, info);
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        cameraView = new TestCameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @Override public void onImageCaptured(File file) { captured.set(file); }
            @Override public void onFailure() { failures.incrementAndGet(); }
        });
        module = new LegacyCameraModule(cameraView);
        output = new File(context.getCacheDir(), "legacy-finish.jpg");
    }

    @After
    public void tearDown() {
        module.close();
        idle();
        cameraView.release();
        ShadowCamera.clearCameraInfo();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    @Test
    public void aPictureClosedAfterItsShutterIsSavedBeforeTheCameraGoes() {
        module.open();
        idle();
        Camera camera = currentCamera();
        module.takePicture(output);
        idle();

        module.close();
        idle();
        assertEquals("nothing is reported before the picture arrives", 0, failures.get());
        assertFalse("the camera is kept for it", isReleased(camera));

        ShadowSlowPictureCamera.deliverPicture(JPEG);
        idle();

        assertEquals(output, captured.get());
        assertEquals(0, failures.get());
        assertTrue("and released once it has it", isReleased(camera));
    }

    @Test
    public void aPictureClosedBeforeItsShutterFailsAtOnce() {
        ShadowSlowPictureCamera.holdShutter();
        module.open();
        idle();
        Camera camera = currentCamera();
        module.takePicture(output);
        idle();

        module.close();
        idle();

        assertEquals(1, failures.get());
        assertTrue(isReleased(camera));
        assertNull(captured.get());
    }

    @Test
    public void aClosedCameraGivesUpOnAPictureThatNeverComes() {
        module.open();
        idle();
        Camera camera = currentCamera();
        module.takePicture(output);
        idle();
        module.close();
        idle();

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(
                ReflectionHelpers.<Long>getStaticField(ICameraModule.class,
                        "FINISH_PICTURE_TIMEOUT_MILLIS")));

        assertEquals(1, failures.get());
        assertNull(captured.get());
        assertTrue(isReleased(camera));
    }

    /** Opening again waits for the camera still finishing, which an old device opens alone. */
    @Test
    public void reopeningWaitsForThePicture() {
        module.open();
        idle();
        module.takePicture(output);
        idle();
        module.close();
        module.open();
        idle();
        assertNull("nothing opens over a camera still finishing a picture", currentCameraOrNull());

        ShadowSlowPictureCamera.deliverPicture(JPEG);
        idle();

        assertEquals(output, captured.get());
        assertNotNull("and the camera opens once it has finished", currentCameraOrNull());
    }

    /** A camera closed again before the picture is in stays closed once it is. */
    @Test
    public void aCloseWhileFinishingCancelsAReopen() {
        module.open();
        idle();
        module.takePicture(output);
        idle();
        module.close();
        module.open();
        module.close();
        idle();

        ShadowSlowPictureCamera.deliverPicture(JPEG);
        idle();

        assertEquals(output, captured.get());
        assertNull(currentCameraOrNull());
    }

    private Camera currentCamera() {
        Camera camera = currentCameraOrNull();
        assertNotNull("the camera should be open", camera);
        return camera;
    }

    private Camera currentCameraOrNull() {
        return ReflectionHelpers.getField(module, "mCamera");
    }

    private static boolean isReleased(Camera camera) {
        ShadowCamera shadow = Shadow.extract(camera);
        return shadow.isReleased();
    }

    private static void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
}
