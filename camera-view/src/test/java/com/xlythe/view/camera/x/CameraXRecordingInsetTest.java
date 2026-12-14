package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;

import androidx.camera.core.CameraSelector;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CameraViewAccess;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.shadow.ShadowAnnouncingConcurrentCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.v2.FakeCamera2;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Which cameras CameraX can preview beside one that records, which is all a recording inset asks
 * of the other camera: a concurrent set holding this camera and one facing the other way. CameraX
 * binds the two together, so only a second recording would end the first.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingConcurrentCameraManager.class,
                ShadowListingCamcorderProfile.class, ShadowCallbackCameraCaptureSession.class,
                ShadowConfigurableCameraDevice.class, ShadowInjectableImageReader.class,
                ShadowFrameSurfaceTexture.class, ShadowAvailableTextureView.class})
public class CameraXRecordingInsetTest {
    /** The back camera's camera2 id. */
    private static final String BACK = "0";
    /** The front camera's. */
    private static final String FRONT = "1";
    /** A second back camera's. */
    private static final String WIDE = "2";

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowAnnouncingConcurrentCameraManager.reset();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        // A provider left by an earlier test class describes that test's cameras.
        FakeCameraXHost.shutDownCameraX();
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
    }

    @After
    public void tearDown() {
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        ShadowAnnouncingConcurrentCameraManager.reset();
    }

    /** A CameraX view previews the other lens beside its recording where the device streams both. */
    @Test
    public void theOtherLensPreviewsBesideARecordingWhereTheDeviceStreamsBoth() {
        ShadowAnnouncingConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);

        assertTrue(previewsFrontBesideRecording());
    }

    /** And not where the device runs one camera at a time. */
    @Test
    public void notWhereTheDeviceRunsOneCameraAtATime() {
        assertFalse(previewsFrontBesideRecording());
    }

    /** The back and front cameras listed together can be. */
    @Test
    public void aConcurrentPairCanBeRecordedTogether() {
        List<Map<String, Integer>> sets = Collections.singletonList(set(
                BACK, CameraSelector.LENS_FACING_BACK, FRONT, CameraSelector.LENS_FACING_FRONT));

        assertTrue(CameraXModule.holdsPair(sets, BACK, CameraSelector.LENS_FACING_FRONT));
        assertTrue(CameraXModule.holdsPair(sets, FRONT, CameraSelector.LENS_FACING_BACK));
    }

    /** A device that lists no concurrent sets runs one camera at a time. */
    @Test
    public void noConcurrentSetsMeansNoPair() {
        assertFalse(CameraXModule.holdsPair(Collections.<Map<String, Integer>>emptyList(), BACK,
                CameraSelector.LENS_FACING_FRONT));
    }

    /** A set without this camera says nothing about it. */
    @Test
    public void aSetWithoutThisCameraIsNoPair() {
        List<Map<String, Integer>> sets = Collections.singletonList(set(
                WIDE, CameraSelector.LENS_FACING_BACK, FRONT, CameraSelector.LENS_FACING_FRONT));

        assertFalse(CameraXModule.holdsPair(sets, BACK, CameraSelector.LENS_FACING_FRONT));
    }

    /** Two back cameras together are no pair for a view on the front lens. */
    @Test
    public void twoCamerasFacingOneWayAreNoPairForTheOtherLens() {
        List<Map<String, Integer>> sets = Arrays.asList(
                set(BACK, CameraSelector.LENS_FACING_BACK, WIDE, CameraSelector.LENS_FACING_BACK),
                set(WIDE, CameraSelector.LENS_FACING_BACK, FRONT,
                        CameraSelector.LENS_FACING_FRONT));

        assertFalse(CameraXModule.holdsPair(sets, BACK, CameraSelector.LENS_FACING_FRONT));
        assertFalse("the same lens", CameraXModule.holdsPair(
                sets, BACK, CameraSelector.LENS_FACING_BACK));
        assertTrue(CameraXModule.holdsPair(sets, WIDE, CameraSelector.LENS_FACING_FRONT));
    }

    /**
     * Opens a CameraX view on the back camera and asks whether a view on the front lens can
     * preview beside its recording.
     */
    private static boolean previewsFrontBesideRecording() {
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        FakeCameraXHost host;
        try {
            host = new FakeCameraXHost();
        } finally {
            CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        }
        try {
            CameraView view = host.getCameraView();
            assertEquals(CameraView.Backend.CAMERA_X, view.getBackend());
            ICameraModule module = CameraViewAccess.getCameraModule(view);
            view.open();
            assertTrue("the camera binds", FakeCameraXHost.awaitBind((CameraXModule) module));
            assertFalse("the same lens",
                    module.canPreviewBesideRecording(CameraView.LensFacing.BACK));
            return module.canPreviewBesideRecording(CameraView.LensFacing.FRONT);
        } finally {
            host.release();
        }
    }

    private static Map<String, Integer> set(String first, int firstFacing, String second,
            int secondFacing) {
        Map<String, Integer> set = new HashMap<>();
        set.put(first, firstFacing);
        set.put(second, secondFacing);
        return set;
    }
}
