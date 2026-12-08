package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCameraManager;

/**
 * Which cameras the CameraX backend reports before CameraX has started, as an app asks while it
 * lays out its lens picker: the ones the camera service lists, as the Camera2 backend reports
 * them, rather than a guess.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class})
public class CameraXHasCameraTest {
    /** The view the module is for. */
    private FakeCameraXHost host;
    /** The module, made at the start of each test and not yet ready. */
    private CameraXModule module;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(false);
        FakeCameraXHost.shutDownCameraX();
        host = new FakeCameraXHost();
    }

    @After
    public void tearDown() {
        if (module != null) {
            module.close();
        }
        FakeCameraXHost.idle();
        host.release();
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** The front camera, and one plugged in, are there before CameraX says so. */
    @Test
    public void everyCameraIsReportedBeforeCameraXStarts() {
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.plugInUsbCamera(context);

        module = new CameraXModule(host.getCameraView());

        assertTrue("the back camera", module.hasCamera(CameraView.LensFacing.BACK));
        assertTrue("the front camera", module.hasCamera(CameraView.LensFacing.FRONT));
        assertTrue("the front camera, asked the older way", module.hasFrontFacingCamera());
        assertTrue("the plugged-in camera", module.hasCamera(CameraView.LensFacing.EXTERNAL));
    }

    /** A camera that only measures depth isn't reported, since CameraX won't list it. */
    @Test
    public void aCameraCameraXWontListIsNotReported() {
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.plugInUsbCamera(context);
        FakeCamera2.setCharacteristic(context, FakeCamera2.USB_ID,
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                new int[] {CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT});

        module = new CameraXModule(host.getCameraView());

        assertFalse("a depth camera", module.hasCamera(CameraView.LensFacing.EXTERNAL));
    }

    /** A device with only a front camera has no back one, before CameraX starts as after. */
    @Test
    public void aMissingBackCameraIsNotAssumed() {
        Context context = RuntimeEnvironment.getApplication();
        ShadowCameraManager cameras = Shadow.extract(context.getSystemService(CameraManager.class));
        cameras.removeCamera(FakeCamera2.BACK_ID);

        module = new CameraXModule(host.getCameraView());

        assertFalse("no back camera", module.hasCamera(CameraView.LensFacing.BACK));
        assertTrue("the front camera", module.hasCamera(CameraView.LensFacing.FRONT));
    }

    /**
     * Asked before there is a view, with CameraX the default backend, the answer is the one the
     * CameraX backend gives: a depth-only camera that Camera2 would open isn't there.
     */
    @Test
    public void askedBeforeThereIsAViewTheAnswerIsCameraXs() {
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.plugInUsbCamera(context);
        FakeCamera2.setCharacteristic(context, FakeCamera2.USB_ID,
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                new int[] {CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT});
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);

        assertFalse("a depth camera",
                CameraView.hasCamera(context, CameraView.LensFacing.EXTERNAL));

        module = new CameraXModule(host.getCameraView());
        for (CameraView.LensFacing lens : CameraView.LensFacing.values()) {
            assertEquals(lens.toString(), module.hasCamera(lens),
                    CameraView.hasCamera(context, lens));
        }
    }
}
