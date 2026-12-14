package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;

import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.util.ReflectionHelpers;

/**
 * Where a toggle takes the old camera API. A phone can list more than one camera on a side to it:
 * a Galaxy S25 Ultra lists back, front, front. A toggle goes to the first camera on the other
 * side, as {@link LegacyCameraModule#setLensFacing} picks it, so it never goes from the front
 * camera to the other front one.
 *
 * <p>These assert the camera picked rather than a reopen: the module only reopens when the owning
 * CameraView reports itself open, which a test driving the module directly cannot arrange.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 29)
public class LegacyToggleCameraTest {
    /** The view the module draws its preview into. */
    private TestCameraView cameraView;

    /** The backend under test. */
    private LegacyCameraModule module;

    /** Supplies the SurfaceTexture a TextureView never produces without a hardware layer. */
    private static class TestCameraView extends CameraView {
        /** The texture the module previews into. */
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
        Context context = RuntimeEnvironment.getApplication();
        cameraView = new TestCameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        module = new LegacyCameraModule(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        cameraView.release();
        ShadowCamera.clearCameraInfo();
    }

    /** Listed back, front, front, as the S25 Ultra lists them: the toggle goes back and forth. */
    @Test
    public void aSecondFrontCameraIsNotToggledTo() {
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);
        addCamera(2, Camera.CameraInfo.CAMERA_FACING_FRONT);
        module.open();
        assertEquals(0, activeCamera());

        for (int round = 1; round <= 3; round++) {
            module.toggleCamera();
            assertEquals("the front camera in round " + round, 1, activeCamera());
            assertTrue(module.isUsingFrontFacingCamera());

            module.toggleCamera();
            assertEquals("the back camera in round " + round, 0, activeCamera());
            assertFalse(module.isUsingFrontFacingCamera());
        }
    }

    /** Listed front, front, back: the back camera is last, and a toggle still reaches it. */
    @Test
    public void theBackCameraIsReachedWhereverItIsListed() {
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_FRONT);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);
        addCamera(2, Camera.CameraInfo.CAMERA_FACING_BACK);
        module.setLensFacing(CameraView.LensFacing.FRONT);
        assertEquals(0, activeCamera());

        module.toggleCamera();
        assertEquals(2, activeCamera());
        assertFalse(module.isUsingFrontFacingCamera());

        module.toggleCamera();
        assertEquals(0, activeCamera());
        assertTrue(module.isUsingFrontFacingCamera());
    }

    /** Before the camera has opened, a toggle goes from the back camera it would open first. */
    @Test
    public void aToggleBeforeOpeningGoesToTheFront() {
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);
        addCamera(2, Camera.CameraInfo.CAMERA_FACING_FRONT);

        module.toggleCamera();

        assertEquals(1, activeCamera());
        assertTrue(module.isUsingFrontFacingCamera());
    }

    /** Where every camera faces the same way, a toggle steps to the next one, and round again. */
    @Test
    public void camerasAllOnOneSideAreSteppedThrough() {
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_BACK);
        module.open();

        module.toggleCamera();
        assertEquals(1, activeCamera());

        module.toggleCamera();
        assertEquals(0, activeCamera());
    }

    /** The camera index the module has picked. */
    private int activeCamera() {
        return ReflectionHelpers.getField(module, "mActiveCamera");
    }

    private static void addCamera(int id, int facing) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = facing == Camera.CameraInfo.CAMERA_FACING_FRONT ? 270 : 90;
        ShadowCamera.addCameraInfo(id, info);
    }
}
