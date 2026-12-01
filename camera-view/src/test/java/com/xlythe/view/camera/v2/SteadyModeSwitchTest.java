package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Matrix;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Camera2 keeps the preview still across a recording because it never changes it: the session
 * that records sizes its preview stream exactly as the picture session does, so the view's
 * transform is the same before, during and after.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowGeotaggingMediaRecorder.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class SteadyModeSwitchTest {
    private Context context;
    private TransformRecordingCameraView cameraView;
    private Camera2Module module;
    private File output;

    /** A view that remembers every transform the backend gives its preview. */
    private static final class TransformRecordingCameraView extends FakeCamera2.TestCameraView {
        /** Every transform set on the preview, in order. */
        final List<Matrix> transforms = new ArrayList<>();

        TransformRecordingCameraView(Context context) {
            super(context);
        }

        @Override
        protected void setTransform(@NonNull Matrix matrix) {
            transforms.add(new Matrix(matrix));
            super.setTransform(matrix);
        }
    }

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = new TransformRecordingCameraView(context);
        cameraView.layout(0, 0, 1080, 1440);
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "steady-test.mp4");
        // Robolectric runs no resetter for a shadow a test declares itself.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowGeotaggingMediaRecorder.forgetLocation();
    }

    @After
    public void tearDown() {
        module.close();
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    @NonNull
    private Camera2Module.Session activeSession() {
        return ReflectionHelpers.getField(module, "mActiveSession");
    }

    @NonNull
    private int[] previewSize() {
        SessionImpl.CameraSurface surface = ((PreviewSession) activeSession()).getPreviewSurface();
        return new int[] {surface.getWidth(), surface.getHeight()};
    }

    @Test
    public void theRecordingSessionShowsThePreviewTheSameSize() {
        module.open();
        FakeCamera2.idleMainLooper();
        int[] picture = previewSize();

        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertTrue(activeSession() instanceof VideoSession);
        int[] video = previewSize();

        assertEquals(picture[0], video[0]);
        assertEquals(picture[1], video[1]);
    }

    @Test
    public void startingAndStoppingARecordingLeavesTheTransformAlone() {
        module.open();
        FakeCamera2.idleMainLooper();
        assertFalse("opening should have set a transform", cameraView.transforms.isEmpty());
        Matrix framed = cameraView.transforms.get(cameraView.transforms.size() - 1);
        cameraView.transforms.clear();

        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertTrue(module.isRecording());
        for (Matrix transform : cameraView.transforms) {
            assertEquals("recording moved the preview", framed, transform);
        }

        module.stopRecording();
        FakeCamera2.idleMainLooper();
        assertFalse(module.isRecording());
        for (Matrix transform : cameraView.transforms) {
            assertEquals("stopping moved the preview", framed, transform);
        }
    }
}
