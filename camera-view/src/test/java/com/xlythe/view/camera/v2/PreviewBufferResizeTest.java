package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.util.Size;

import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.TextureViewResizes;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * A resize while the Camera2 backend streams leaves the preview's buffers at the size the
 * preview session chose, rather than the view's size TextureView resets them to.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowFrameSurfaceTexture.class})
public class PreviewBufferResizeTest {
    /** A view size no camera output has, so buffers at it can only come from the resize. */
    private static final Size RESIZED = new Size(1037, 1871);

    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowFrameSurfaceTexture.reset();
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    @Test
    public void aResizeLeavesThePreviewAtTheSessionsSize() {
        module.open();
        FakeCamera2.idleMainLooper();
        SurfaceTexture texture = cameraView.getSurfaceTexture();
        Size streamed = ShadowFrameSurfaceTexture.bufferSizeOf(texture);
        assertNotNull("the preview session sizes the buffers it streams into", streamed);
        assertNotEquals(RESIZED, streamed);

        TextureViewResizes.resize(cameraView, texture, RESIZED);

        assertEquals(streamed, ShadowFrameSurfaceTexture.bufferSizeOf(texture));
    }

    /** Once nothing streams, the buffers are the view's to size again. */
    @Test
    public void aResizeAfterClosingFollowsTheView() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.close();
        FakeCamera2.idleMainLooper();
        SurfaceTexture texture = cameraView.getSurfaceTexture();

        TextureViewResizes.resize(cameraView, texture, RESIZED);

        assertEquals(RESIZED, ShadowFrameSurfaceTexture.bufferSizeOf(texture));
    }
}
