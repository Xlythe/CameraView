package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.util.Size;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;

/**
 * The preview size is chosen to cover the view as the camera's frames lie, turned onto the view
 * as the preview is: a portrait view on a landscape sensor asks for a landscape stream (#472).
 * Asked for upright, it wanted a stream taller than any the sensor gives, and took the largest
 * instead, which on a Galaxy S25 Ultra's front camera is cropped. The fake camera offers 1080p,
 * 720p and 480p, and the view here is 600x1000: 720p, turned, covers it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = ShadowCallbackCameraCaptureSession.class)
public class PreviewSizeTurnTest {
    private final Context context = RuntimeEnvironment.getApplication();
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        FakeCamera2.addBackAndFrontCameras(context);
    }

    @After
    public void tearDown() {
        if (module != null) {
            module.close();
            FakeCamera2.idleMainLooper();
            cameraView.release();
        }
        ShadowCallbackCameraCaptureSession.reset();
    }

    /** A portrait view on the back camera, whose sensor lies a quarter turn from it. */
    @Test
    public void aPortraitViewTakesTheSmallestStreamThatCoversItTurned() throws Exception {
        open(600, 1000, 0, CameraView.LensFacing.BACK);

        assertEquals(FakeCamera2.SIZE_720P, previewSize());
    }

    /** The front camera's sensor lies the other way, and is turned onto the view the same. */
    @Test
    public void theFrontCameraIsTurnedTheSame() throws Exception {
        open(600, 1000, 0, CameraView.LensFacing.FRONT);

        assertEquals(FakeCamera2.SIZE_720P, previewSize());
    }

    /** Held sideways, the same view gets the same stream, as it did before. */
    @Test
    public void heldSidewaysTheSameViewGetsTheSameStream() throws Exception {
        open(1000, 600, 90, CameraView.LensFacing.FRONT);

        assertEquals(FakeCamera2.SIZE_720P, previewSize());
    }

    /** A view no stream covers still takes the largest. */
    @Test
    public void aViewNoStreamCoversTakesTheLargest() throws Exception {
        open(1440, 3120, 0, CameraView.LensFacing.FRONT);

        assertEquals(FakeCamera2.SIZE_1080P, previewSize());
    }

    private void open(int width, int height, int displayRotation, CameraView.LensFacing facing) {
        cameraView = new FakeCamera2.TestCameraView(context) {
            @Override
            protected int getDisplayRotation() {
                return displayRotation;
            }
        };
        cameraView.layout(0, 0, width, height);
        module = new Camera2Module(cameraView);
        module.setLensFacing(facing);
        module.open();
        FakeCamera2.idleMainLooper();
    }

    /** The size the preview was configured at. */
    private Size previewSize() throws ReflectiveOperationException {
        Field field = Camera2Module.class.getDeclaredField("mActiveSession");
        field.setAccessible(true);
        return ((PreviewSession) field.get(module)).getPreviewSurface().mSize;
    }
}
