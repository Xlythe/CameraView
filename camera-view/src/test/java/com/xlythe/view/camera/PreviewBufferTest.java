package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;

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
 * Which stream's size a CameraView keeps its preview's buffers at through a resize, when one
 * stream replaces another.
 *
 * <p>A backend's next stream can ask for its size before the stream it replaces lets go of the
 * preview: CameraX hands over a new surface request before it releases the old surface. The old
 * stream letting go then must not take the new stream's size with it.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowFrameSurfaceTexture.class})
public class PreviewBufferTest {
    /** The size the first stream writes at. */
    private static final Size FIRST = new Size(1280, 720);
    /** The size the stream replacing it writes at. */
    private static final Size SECOND = new Size(1920, 1080);
    /** A view size neither stream has, so buffers at it can only come from the resize. */
    private static final Size RESIZED = new Size(1037, 1871);

    private CameraView cameraView;
    private SurfaceTexture texture;

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowFrameSurfaceTexture.reset();
        cameraView = new CameraView(RuntimeEnvironment.getApplication());
        texture = new SurfaceTexture(0);
    }

    @After
    public void tearDown() {
        texture.release();
    }

    @Test
    public void theReplacedStreamLettingGoKeepsTheNewStreamsSize() {
        Object first = new Object();
        Object second = new Object();
        cameraView.setPreviewBufferSize(first, texture, FIRST.getWidth(), FIRST.getHeight());
        cameraView.setPreviewBufferSize(second, texture, SECOND.getWidth(), SECOND.getHeight());

        cameraView.clearPreviewBufferSize(first);
        TextureViewResizes.resize(cameraView, texture, RESIZED);

        assertEquals(SECOND, ShadowFrameSurfaceTexture.bufferSizeOf(texture));
    }

    @Test
    public void theCurrentStreamLettingGoHandsTheBuffersBackToTheView() {
        Object stream = new Object();
        cameraView.setPreviewBufferSize(stream, texture, FIRST.getWidth(), FIRST.getHeight());

        cameraView.clearPreviewBufferSize(stream);
        TextureViewResizes.resize(cameraView, texture, RESIZED);

        assertEquals(RESIZED, ShadowFrameSurfaceTexture.bufferSizeOf(texture));
    }

    @Test
    public void withNoStreamAResizeFollowsTheView() {
        TextureViewResizes.resize(cameraView, texture, RESIZED);

        assertEquals(RESIZED, ShadowFrameSurfaceTexture.bufferSizeOf(texture));
    }
}
