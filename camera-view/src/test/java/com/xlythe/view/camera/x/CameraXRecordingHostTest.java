package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;

import androidx.camera.core.Camera;
import androidx.camera.core.CameraEffect;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.Preview;
import androidx.camera.video.Recorder;
import androidx.camera.video.VideoCapture;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.List;

/**
 * Which outputs the render thread a recording is drawn through targets (#525).
 *
 * <p>With the preview stabilized, CameraX shares one stream between the preview and the recording,
 * and the render thread targets both so it draws them in one pass. Binding a recording needs GL,
 * which a JVM doesn't have (see {@link CameraXHarnessTest}), so the effects are asked for as the
 * bind asks for them, with a recording built but not bound. API 33 and up, where Camera2 has
 * preview stabilization; one method, as ProcessCameraProvider is a process singleton.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowListingCamcorderProfile.class, ShadowCallbackCameraCaptureSession.class,
                ShadowConfigurableCameraDevice.class, ShadowInjectableImageReader.class,
                ShadowFrameSurfaceTexture.class, ShadowRecordingGles20.class})
public class CameraXRecordingHostTest {
    @Test
    public void aStabilizedPreviewIsDrawnInTheRecordingsPass() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        // A provider left by an earlier test class describes that test's cameras.
        FakeCameraXHost.shutDownCameraX();
        Application application = RuntimeEnvironment.getApplication();
        shadowOf(application).grantPermissions(Manifest.permission.CAMERA);
        FakeCameraXHost host = new FakeCameraXHost();
        FakeCamera2.addExposureAndStabilization(application, FakeCamera2.BACK_ID);
        CameraXModule module = new CameraXModule(host.getCameraView());
        try {
            // Cropped to the view's shape, so CameraX would draw the recording itself.
            module.setAspectRatio(CameraView.AspectRatio.VIEW);
            module.setStabilizationMode(CameraView.StabilizationMode.PREVIEW);
            module.open();
            awaitBind(module);
            Preview preview = ReflectionHelpers.getField(module, "mPreview");
            assertTrue("the preview is bound stabilized", preview.isPreviewStabilizationEnabled());
            Camera camera = ReflectionHelpers.getField(module, "mActiveCamera");
            CameraInfo cameraInfo = camera.getCameraInfo();
            ReflectionHelpers.setField(module, "mVideoCapture",
                    VideoCapture.withOutput(new Recorder.Builder().build()));
            assertTrue("the recording is drawn through the render thread",
                    ReflectionHelpers.<Boolean>callInstanceMethod(
                            module, "routesRecordingThroughHost"));

            CameraEffect shared = onlyEffect(module, cameraInfo, true);
            assertEquals("the render thread draws the preview with the recording",
                    CameraEffect.PREVIEW | CameraEffect.VIDEO_CAPTURE, shared.getTargets());
            assertEquals("and stays up while the bind is the same", shared,
                    onlyEffect(module, cameraInfo, true));

            CameraEffect ownPreview = onlyEffect(module, cameraInfo, false);
            assertEquals("beside a custom stream or an HDR preview, it draws the recording alone",
                    CameraEffect.VIDEO_CAPTURE, ownPreview.getTargets());
            assertNotSame("made again for its new targets", shared, ownPreview);

            module.setStabilizationMode(CameraView.StabilizationMode.OFF);
            assertEquals("an unsteadied preview isn't drawn with the recording",
                    CameraEffect.VIDEO_CAPTURE,
                    onlyEffect(module, cameraInfo, true).getTargets());
        } finally {
            ReflectionHelpers.setField(module, "mVideoCapture", null);
            ReflectionHelpers.callInstanceMethod(module, "releaseRecordingHost");
            module.close();
            FakeCameraXHost.idle();
            host.release();
            FakeCameraXHost.shutDownCameraX();
        }
    }

    /** The one effect a bind of the module, with no effect of the caller's, would carry. */
    private static CameraEffect onlyEffect(CameraXModule module, CameraInfo cameraInfo,
            boolean ordinaryPreview) {
        List<CameraEffect> effects = ReflectionHelpers.callInstanceMethod(module,
                "reconcileEffects",
                ClassParameter.from(boolean.class, false),
                ClassParameter.from(CameraInfo.class, cameraInfo),
                ClassParameter.from(boolean.class, ordinaryPreview));
        assertEquals("one effect, the render thread's: " + effects, 1, effects.size());
        assertNotNull(effects.get(0));
        assertFalse("GL runs here", (Boolean) ReflectionHelpers.getField(module, "mGlUnavailable"));
        return effects.get(0);
    }

    private static void awaitBind(CameraXModule module) {
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
    }
}
