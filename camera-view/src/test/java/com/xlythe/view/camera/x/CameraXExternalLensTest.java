package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.camera.camera2.Camera2Config;
import androidx.camera.lifecycle.ProcessCameraProvider;

import com.google.common.util.concurrent.ListenableFuture;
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
 *
 * <p>CameraX is a process-wide singleton that keeps the cameras it found as it started, and it
 * outlives a test class in Robolectric's sandbox. So this test starts CameraX afresh once the
 * camera is plugged in, and shuts it down after, so the next host starts it again with only the
 * cameras the camera service then has, and the display of the test running then.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class})
public class CameraXExternalLensTest {
    @Test
    public void aPluggedInCameraBindsWhenAskedFor() throws Exception {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(false);
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.plugInUsbCamera(context);
        FakeCameraXHost host = new FakeCameraXHost();
        restartCameraX(context);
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
            FakeCameraXHost.shutDownCameraX();
        }
    }

    /**
     * Shuts CameraX down and configures it again, so the next to ask for it starts it afresh and
     * lists the cameras there are then.
     */
    private static void restartCameraX(Context context) throws Exception {
        ProcessCameraProvider provider = await(ProcessCameraProvider.getInstance(context));
        await(provider.shutdownAsync());
        ProcessCameraProvider.configureInstance(Camera2Config.defaultConfig());
    }

    /**
     * Waits for CameraX, idling the main looper meanwhile, which is where it completes its work:
     * blocking the main thread on the future would never let it.
     */
    private static <T> T await(ListenableFuture<T> future) throws Exception {
        for (int attempt = 0; attempt < 250 && !future.isDone(); attempt++) {
            FakeCameraXHost.idle();
            Thread.sleep(20);
        }
        assertTrue("CameraX did not answer within five seconds", future.isDone());
        return future.get();
    }
}
