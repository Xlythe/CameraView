package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraExtensionCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.util.Range;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowCameraExtensionCharacteristics;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.Collections;
import java.util.Set;

/**
 * A lens switch in one of the camera's own photo modes never reads the mode's characteristics on
 * the main thread.
 *
 * <p>CameraX reads them afresh, from the phone maker's extension service over binder, for each
 * question about a camera running its own photo mode, and for each zoom request. A Galaxy S25
 * took some 60 ms a read, and a switch made dozens on the main thread. API 35 and up, where
 * CameraX reads the mode's characteristics from Camera2; one method, as ProcessCameraProvider and
 * ExtensionsManager are process singletons.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXPhotoModeSwitchTest {
    @Test
    public void aLensSwitchInAPhotoModeReadsNothingOnTheMainThread() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        // A provider or ExtensionsManager left by an earlier test describes that test's cameras.
        FakeCameraXHost.shutDownCameraX();
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        FakeCameraXHost host = new FakeCameraXHost(() -> {
            // CameraX binds a mode's stills at a size the camera also lists for its own streams.
            try {
                for (String id : new String[] {FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID}) {
                    FakeCamera2.addOutputSize(RuntimeEnvironment.getApplication(), id,
                            ShadowCameraExtensionCharacteristics.JPEG_SIZE);
                }
            } catch (CameraAccessException e) {
                throw new AssertionError(e);
            }
            // A night mode that zooms, as a Galaxy S25's does, which CameraX asks about for
            // every zoom question.
            int[] night = {CameraExtensionCharacteristics.EXTENSION_NIGHT};
            Set<CaptureRequest.Key> zooms =
                    Collections.singleton(CaptureRequest.CONTROL_ZOOM_RATIO);
            Range<Float> zoom = new Range<>(1f, 4f);
            ShadowCameraExtensionCharacteristics.setExtensions(FakeCamera2.BACK_ID, night, zooms,
                    zoom);
            ShadowCameraExtensionCharacteristics.setExtensions(FakeCamera2.FRONT_ID, night, zooms,
                    zoom);
        });
        CameraView view = host.getCameraView();
        CameraXModule module = ReflectionHelpers.getField(view, "mCameraModule");
        try {
            view.open();
            assertTrue("the back camera binds", FakeCameraXHost.awaitBind(module));
            assertTrue("CameraX lists the photo modes", FakeCameraXHost.await(
                    () -> view.isPhotoModeSupported(CameraView.PhotoMode.NIGHT)));
            long before = module.bindGenerationForTesting();
            view.setPhotoMode(CameraView.PhotoMode.NIGHT);
            assertTrue("the back camera binds in its night mode", FakeCameraXHost.await(
                    () -> module.bindGenerationForTesting() > before
                            && module.isCameraBoundForTesting()
                            && ReflectionHelpers.<Boolean>getField(module, "mBindsOwnPhotoMode")));

            for (CameraView.LensFacing lens : new CameraView.LensFacing[] {
                    CameraView.LensFacing.FRONT, CameraView.LensFacing.BACK,
                    CameraView.LensFacing.FRONT}) {
                // What the module asks ahead after a bind, which a person takes longer than to
                // switch.
                FakeCameraXHost.awaitCharacteristics();
                int readsBefore = ShadowCameraExtensionCharacteristics.getMainThreadReads();
                long generation = module.bindGenerationForTesting();
                view.setLensFacing(lens);
                assertTrue("the " + lens + " camera binds", FakeCameraXHost.await(
                        () -> module.bindGenerationForTesting() > generation
                                && module.isCameraBoundForTesting()));
                int reads = ShadowCameraExtensionCharacteristics.getMainThreadReads() - readsBefore;

                assertEquals(lens, view.getLensFacing());
                assertEquals("night mode characteristics the main thread read switching to the "
                        + lens + " camera", 0, reads);
            }
        } finally {
            view.close();
            FakeCameraXHost.idle();
            host.release();
            FakeCameraXHost.shutDownCameraX();
            CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        }
    }
}
