package com.xlythe.view.camera.x;

import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.hardware.camera2.CameraExtensionCharacteristics;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowCameraExtensionCharacteristics;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.shadow.ShadowMainThreadCharacteristicsCameraManager;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.Collections;

/**
 * The CameraX backend never asks the camera service on the main thread which photo modes a
 * camera has.
 *
 * <p>Starting up, CameraX reads the cameras' photo modes until it finds one that has any, and
 * reads the rest only when asked. The back camera lists one here, so the front camera's are left
 * for the module to ask about off the main thread before it shows them. API 33 and up, where
 * CameraX reads photo modes from Camera2; one method, as ProcessCameraProvider and
 * ExtensionsManager are process singletons.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowMainThreadCharacteristicsCameraManager.class,
                ShadowListingCamcorderProfile.class, ShadowCallbackCameraCaptureSession.class,
                ShadowConfigurableCameraDevice.class, ShadowInjectableImageReader.class,
                ShadowFrameSurfaceTexture.class})
public class CameraXPhotoModeThreadTest {
    @Test
    public void theMainThreadNeverAsksForPhotoModes() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowMainThreadCharacteristicsCameraManager.reset();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        // A provider or ExtensionsManager left by an earlier test describes that test's cameras.
        FakeCameraXHost.shutDownCameraX();
        Application application = RuntimeEnvironment.getApplication();
        shadowOf(application).grantPermissions(Manifest.permission.CAMERA);
        FakeCameraXHost host = new FakeCameraXHost(
                () -> ShadowCameraExtensionCharacteristics.setExtensions(FakeCamera2.BACK_ID,
                        new int[] {CameraExtensionCharacteristics.EXTENSION_BOKEH},
                        Collections.emptySet(), null));
        ShadowMainThreadCharacteristicsCameraManager.reset();
        CameraXModule module = new CameraXModule(host.getCameraView());
        try {
            module.open();
            assertTrue("CameraX lists the photo modes", FakeCameraXHost.await(
                    () -> ReflectionHelpers.getField(module, "mExtensionsManager") != null));
            module.setLensFacing(CameraView.LensFacing.FRONT);
            assertTrue("the front camera is chosen",
                    FakeCameraXHost.await(module::isUsingFrontFacingCamera));
            FakeCameraXHost.idle();

            assertTrue("the main thread asked the camera service for characteristics: "
                            + ShadowMainThreadCharacteristicsCameraManager.mainThreadCalls(),
                    ShadowMainThreadCharacteristicsCameraManager.mainThreadCalls().isEmpty());
        } finally {
            module.close();
            FakeCameraXHost.idle();
            host.release();
            FakeCameraXHost.shutDownCameraX();
        }
    }
}
