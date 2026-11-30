package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * The CameraX backend with a USB camera plugged in, as {@link CameraView.LensFacing#EXTERNAL}:
 * CameraX lists it, binds it when asked, and reports it, unmirrored, as Camera2 does.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class})
public class CameraXExternalLensTest {
    @Test
    public void aPluggedInCameraBindsWhenAskedFor() {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(false);
        FakeCameraXHost host = new FakeCameraXHost();
        FakeCamera2.plugInUsbCamera(RuntimeEnvironment.getApplication());
        CameraXModule module = new CameraXModule(host.getCameraView());
        try {
            module.open();
            assertTrue(FakeCameraXHost.awaitBind(module));
            assertEquals("a built-in camera is still the default",
                    CameraView.LensFacing.BACK, module.getLensFacing());
            assertTrue(module.hasCamera(CameraView.LensFacing.EXTERNAL));

            module.setLensFacing(CameraView.LensFacing.EXTERNAL);
            FakeCameraXHost.idle();
            assertTrue("expected a rebind on the external camera",
                    FakeCameraXHost.awaitBind(module));
            assertEquals(CameraView.LensFacing.EXTERNAL, module.getLensFacing());
            assertFalse("an external camera is not mirrored", module.isUsingFrontFacingCamera());

            module.toggleCamera();
            FakeCameraXHost.idle();
            assertTrue(FakeCameraXHost.awaitBind(module));
            assertEquals("a toggle goes from it to the back camera",
                    CameraView.LensFacing.BACK, module.getLensFacing());
        } finally {
            module.close();
            FakeCameraXHost.idle();
            host.release();
        }
    }

    @Test
    public void withNothingPluggedInThereIsNoExternalCamera() {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(false);
        FakeCameraXHost host = new FakeCameraXHost();
        CameraXModule module = new CameraXModule(host.getCameraView());
        try {
            module.open();
            assertTrue(FakeCameraXHost.awaitBind(module));
            assertFalse(module.hasCamera(CameraView.LensFacing.EXTERNAL));

            module.setLensFacing(CameraView.LensFacing.EXTERNAL);
            FakeCameraXHost.idle();

            assertEquals("a lens that is not there is ignored",
                    CameraView.LensFacing.BACK, module.getLensFacing());
        } finally {
            module.close();
            FakeCameraXHost.idle();
            host.release();
        }
    }
}
