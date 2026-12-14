package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowConcurrentCameraManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;

/**
 * Which cameras the old camera API can preview beside one that records, which is all a recording
 * inset asks of the other camera: from API 30, the pair the device lists as streaming together.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowConcurrentCameraManager.class})
public class LegacyRecordingInsetTest {
    /** The view the backend belongs to. */
    private CameraView cameraView;
    /** The backend under test, on the back camera. */
    private LegacyCameraModule module;

    @Before
    public void setUp() {
        ShadowConcurrentCameraManager.reset();
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);
        addCamera(2, Camera.CameraInfo.CAMERA_FACING_BACK);
        Context context = RuntimeEnvironment.getApplication();
        cameraView = new CameraView(context) {
            /** The view's texture, which a TextureView never makes without a hardware layer. */
            private final SurfaceTexture mTexture = new SurfaceTexture(0);

            @Override
            public SurfaceTexture getSurfaceTexture() {
                return mTexture;
            }
        };
        module = new LegacyCameraModule(cameraView);
    }

    @After
    public void tearDown() {
        ShadowCamera.clearCameraInfo();
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowConcurrentCameraManager.reset();
    }

    /** The back and front cameras listed together can be. */
    @Test
    public void camerasStreamingTogetherCanBeRecordedTogether() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds("0", "1");

        assertTrue(module.canPreviewBesideRecording(CameraView.LensFacing.FRONT));
        assertFalse("the same lens", module.canPreviewBesideRecording(
                CameraView.LensFacing.BACK));
        assertFalse("the old API opens no external camera",
                module.canPreviewBesideRecording(CameraView.LensFacing.EXTERNAL));
    }

    /** A device that runs one camera at a time can't. */
    @Test
    public void camerasThatDoNotStreamTogetherCannot() {
        assertFalse(module.canPreviewBesideRecording(CameraView.LensFacing.FRONT));

        ShadowConcurrentCameraManager.setConcurrentCameraIds("2", "1");
        assertFalse("a set without this camera",
                module.canPreviewBesideRecording(CameraView.LensFacing.FRONT));
    }

    private static void addCamera(int id, int facing) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = facing == Camera.CameraInfo.CAMERA_FACING_FRONT ? 270 : 90;
        ShadowCamera.addCameraInfo(id, info);
    }
}
