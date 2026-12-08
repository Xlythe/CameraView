package com.xlythe.view.camera.x;

import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.content.Context;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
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

/**
 * The CameraX backend never asks the camera service for a camera's characteristics on the main
 * thread (#539). On a device that's a binder call, which a busy or paused camera HAL held for
 * 7.9 s on a cold start, with the main thread blocked in it.
 *
 * <p>One method, as in {@link CameraXHarnessTest}: ProcessCameraProvider is a process singleton.
 * The module is made after the back camera's characteristics are set, as an app's view is made
 * after the device's cameras exist.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowMainThreadCharacteristicsCameraManager.class,
                ShadowListingCamcorderProfile.class, ShadowCallbackCameraCaptureSession.class,
                ShadowConfigurableCameraDevice.class, ShadowInjectableImageReader.class,
                ShadowFrameSurfaceTexture.class})
public class CameraXCharacteristicsThreadTest {
    /**
     * Opening, the snapshot published as the camera binds, what the camera can do read back,
     * and a switch to the other lens all read characteristics fetched off the main thread.
     */
    @Test
    public void theMainThreadNeverAsksTheCameraService() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowMainThreadCharacteristicsCameraManager.reset();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        // A provider left by an earlier test class describes that test's cameras.
        FakeCameraXHost.shutDownCameraX();
        Context application = RuntimeEnvironment.getApplication();
        shadowOf((android.app.Application) application)
                .grantPermissions(Manifest.permission.CAMERA);
        FakeCameraXHost host = new FakeCameraXHost();
        FakeCamera2.addExposureAndStabilization(application, FakeCamera2.BACK_ID);
        // Setting them asks for them, on this thread, which isn't the module asking.
        ShadowMainThreadCharacteristicsCameraManager.reset();
        CameraXModule module = new CameraXModule(host.getCameraView());
        try {
            module.open();
            awaitBind(module);
            // Read from the characteristics, rather than a default left by a missing read.
            assertTrue("the back camera's optical stabilization is read",
                    module.getSupportedStabilizationModes().contains(
                            CameraView.StabilizationMode.OPTICAL));
            module.getSupportedWhiteBalances();
            module.isColorTemperatureSupported();
            module.isManualFocusSupported();
            module.getMinimumFocusDistance();
            module.isFocusDistanceCalibrated();

            module.setLensFacing(CameraView.LensFacing.FRONT);
            awaitBind(module);
            assertTrue("the front camera is bound", module.isUsingFrontFacingCamera());
            module.getSupportedWhiteBalances();
            module.isManualFocusSupported();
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

    private static void awaitBind(CameraXModule module) {
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
    }
}
