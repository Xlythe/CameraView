package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.util.Size;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.util.ReflectionHelpers;

/**
 * The emulator's back camera crops its 16:9 sizes off centre from its 4:3 ones, so where the
 * recording takes the view's shape, its preview there is 16:9 like the recording. Elsewhere,
 * and on the front camera, the preview is chosen for the view as ever.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class})
public class EmulatorBackPreviewTest {
    /** The view under test: a small 3:4 one, which a 4:3 preview is the smallest to cover. */
    private FakeCamera2.TestCameraView cameraView;

    @Before
    public void setUp() {
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA);
        FakeCamera2.addBackAndFrontCameras(context);
        ShadowCallbackCameraCaptureSession.reset();
        cameraView = FakeCamera2.laidOutCameraView(context, 360, 480);
        cameraView.setAspectRatio(CameraView.AspectRatio.VIEW);
    }

    @After
    public void tearDown() {
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    /** On the emulator, the back camera previews in 16:9 for a recording of the view's shape. */
    @Test
    public void theEmulatorsBackCameraPreviewsWide() {
        ShadowBuild.setHardware("ranchu");

        Size preview = openAndReadPreview();

        assertTrue("16:9, not " + preview, preview.getWidth() * 9 == preview.getHeight() * 16);
    }

    /** A phone's back camera previews at the size that fits the view best, as before. */
    @Test
    public void aPhonesBackCameraPreviewsForTheView() {
        ShadowBuild.setHardware("qcom");

        Size preview = openAndReadPreview();

        assertEquals(FakeCamera2.SIZE_480P, preview);
    }

    /** The emulator's front camera crops alike, so it keeps the size that fits the view best. */
    @Test
    public void theEmulatorsFrontCameraPreviewsForTheView() {
        ShadowBuild.setHardware("ranchu");
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);

        Size preview = openAndReadPreview();

        assertEquals(FakeCamera2.SIZE_480P, preview);
    }

    @NonNull
    private Size openAndReadPreview() {
        cameraView.open();
        FakeCamera2.idleMainLooper();
        assertTrue(cameraView.isOpen());
        Camera2Module module = ReflectionHelpers.getField(cameraView, "mCameraModule");
        Camera2Module.Session session = ReflectionHelpers.getField(module, "mActiveSession");
        assertNotNull("the camera has no session", session);
        SessionImpl.CameraSurface surface = ((PreviewSession) session).getPreviewSurface();
        return new Size(surface.getWidth(), surface.getHeight());
    }
}
