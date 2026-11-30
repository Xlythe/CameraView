package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.hardware.Camera;
import android.os.Looper;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.OpenCameras;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowBusyCamera;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.util.ReflectionHelpers;

/**
 * The old camera API streams one camera at a time, so a second view asking for a camera while
 * the first has one is turned away as it asks, without the camera service being asked at all,
 * and opens once the first lets go.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowAvailableTextureView.class, ShadowBusyCamera.class})
public class LegacyConcurrentCameraTest {
    /** The view with the back camera, which opens first. */
    private CameraView backView;
    /** The view with the front camera, which asks second. */
    private CameraView frontView;

    @Before
    public void setUp() {
        ShadowBusyCamera.reset();
        OpenCameras.resetForTesting();
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA);
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);

        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        backView = new CameraView(context);
        backView.layout(0, 0, 1080, 1920);
        frontView = new CameraView(context);
        frontView.layout(0, 0, 360, 480);
        frontView.setLensFacing(CameraView.LensFacing.FRONT);
    }

    @After
    public void tearDown() {
        frontView.close();
        backView.close();
        idle();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
        OpenCameras.resetForTesting();
    }

    @Test
    public void aSecondCameraIsTurnedAwayAsItAsks() {
        backView.open();
        idle();
        assertTrue(backView.isOpen());
        assertEquals(1, ShadowBusyCamera.getOpenCount());

        frontView.open();
        idle();

        assertFalse(frontView.isOpen());
        assertEquals("ERROR", statusOf(frontView));
        assertEquals("the camera service is not asked for a camera it cannot give",
                1, ShadowBusyCamera.getOpenCount());
        assertTrue("the first view keeps its camera", backView.isOpen());
    }

    @Test
    public void theSecondCameraOpensOnceTheFirstLetsGo() {
        backView.open();
        idle();
        frontView.open();
        idle();
        assertFalse(frontView.isOpen());

        backView.close();
        idle();
        frontView.open();
        idle();

        assertTrue(frontView.isOpen());
    }

    /** The view's lifecycle status, which has no public accessor. */
    private static String statusOf(CameraView view) {
        Object status = ReflectionHelpers.callInstanceMethod(CameraView.class, view, "getStatus");
        return String.valueOf(status);
    }

    private static void addCamera(int id, int facing) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = facing == Camera.CameraInfo.CAMERA_FACING_BACK ? 90 : 270;
        ShadowCamera.addCameraInfo(id, info);
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }
}
