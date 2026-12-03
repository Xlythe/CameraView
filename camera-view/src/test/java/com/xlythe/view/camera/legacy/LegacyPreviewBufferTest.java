package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.util.Size;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.TextureViewResizes;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;

/**
 * A resize while the old camera API streams leaves the preview's buffers at its preview size,
 * rather than the view's size TextureView resets them to.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowFrameSurfaceTexture.class})
public class LegacyPreviewBufferTest {
    /** A view size no camera preview size has, so buffers at it can only come from the resize. */
    private static final Size RESIZED = new Size(1037, 1871);

    private TestCameraView cameraView;
    private LegacyCameraModule module;

    /** Supplies the SurfaceTexture a TextureView never produces without a hardware layer. */
    private static class TestCameraView extends CameraView {
        /** What the camera previews into. */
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
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowFrameSurfaceTexture.reset();
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        ShadowCamera.addCameraInfo(0, info);

        cameraView = new TestCameraView(RuntimeEnvironment.getApplication());
        cameraView.layout(0, 0, 1080, 1920);
        module = new LegacyCameraModule(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        cameraView.release();
        ShadowCamera.clearCameraInfo();
    }

    @Test
    public void aResizeLeavesThePreviewAtThePreviewSize() {
        module.open();
        SurfaceTexture texture = cameraView.getSurfaceTexture();
        Size streamed = ShadowFrameSurfaceTexture.bufferSizeOf(texture);
        assertNotNull("opening sizes the preview's buffers", streamed);
        assertNotEquals(RESIZED, streamed);

        TextureViewResizes.resize(cameraView, texture, RESIZED);

        assertEquals(streamed, ShadowFrameSurfaceTexture.bufferSizeOf(texture));
    }

    /** Once the camera is released, the buffers are the view's to size again. */
    @Test
    public void aResizeAfterClosingFollowsTheView() {
        module.open();
        module.close();
        SurfaceTexture texture = cameraView.getSurfaceTexture();

        TextureViewResizes.resize(cameraView, texture, RESIZED);

        assertEquals(RESIZED, ShadowFrameSurfaceTexture.bufferSizeOf(texture));
    }
}
