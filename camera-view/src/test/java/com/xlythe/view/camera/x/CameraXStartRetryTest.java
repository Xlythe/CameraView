package com.xlythe.view.camera.x;

import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraManager;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

/**
 * A CameraX start that fails once is tried again, and the camera binds.
 *
 * <p>CameraX times the next attempt on its scheduler's looper, whose clock Robolectric holds
 * still, so {@link FakeCameraXHost} retries on the wall clock instead. Without that, a test whose
 * first start failed waited out its whole deadline for a bind that never came.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXStartRetryTest {
    private FakeCameraXHost host;

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        // A provider left by an earlier test class describes that test's cameras and display.
        FakeCameraXHost.shutDownCameraX();
        shadowOf((Application) RuntimeEnvironment.getApplication())
                .grantPermissions(Manifest.permission.CAMERA);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
    }

    @After
    public void tearDown() {
        if (host != null) {
            host.getCameraView().close();
            FakeCameraXHost.idle();
            host.release();
        }
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aStartThatFailsOnceStillBinds() {
        Application application = RuntimeEnvironment.getApplication();
        int failedBefore = FakeCameraXHost.failedStartAttempts();
        // The device claims a front camera and lists none, which fails CameraX's check of the
        // camera list on every attempt while it does.
        host = new FakeCameraXHost(() -> shadowOf(
                (CameraManager) application.getSystemService(Context.CAMERA_SERVICE))
                .removeCamera(FakeCamera2.FRONT_ID));
        CameraView view = host.getCameraView();
        view.open();
        CameraXModule module = ReflectionHelpers.getField(view, "mCameraModule");
        assertTrue("the first attempt fails", FakeCameraXHost.await(
                () -> FakeCameraXHost.failedStartAttempts() > failedBefore));

        // Then it no longer claims one, and the next attempt passes the check.
        shadowOf(application.getPackageManager())
                .setSystemFeature(PackageManager.FEATURE_CAMERA_FRONT, false);

        assertTrue("CameraX tries again, and binds", FakeCameraXHost.awaitBind(module));
    }
}
