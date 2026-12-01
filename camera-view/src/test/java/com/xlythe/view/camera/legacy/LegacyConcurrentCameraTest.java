package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.hardware.Camera;
import android.os.Looper;

import com.xlythe.view.camera.BusyCameraRetry;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.OpenCameras;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowBusyCamera;
import com.xlythe.view.camera.shadow.ShadowConcurrentCameraManager;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;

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
    public void aSecondCameraIsAskedForAsItAlwaysWas() {
        backView.open();
        idle();
        assertTrue(backView.isOpen());

        frontView.open();
        idle();

        assertEquals("the camera service decides, as ever", 2, ShadowBusyCamera.getOpenCount());
        assertTrue(frontView.isOpen());
        assertTrue(backView.isOpen());
    }

    @Test
    public void aHandOverWaitsForTheOldActivityToStop() {
        // Activity A's view has the back camera, and activity B's asks for the front one in its
        // onStart(), before A's onStop(). The camera service refuses it while A's is open.
        backView.open();
        idle();
        ShadowBusyCamera.refuseNextOpens(1);
        frontView.open();
        idle();
        assertNotEquals("B is tried again, not turned away", "ERROR", statusOf(frontView));

        // A's onStop(), inside the window a busy camera is tried again for.
        backView.close();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BusyCameraRetry.WINDOW_MILLIS));

        assertTrue("B has its camera", frontView.isOpen());
        assertEquals("A's entry is gone", 1, OpenCameras.countHolders());
    }

    @Test
    public void handingOverTheSameCameraGivesItToTheNewestView() {
        frontView.setLensFacing(CameraView.LensFacing.BACK);
        backView.open();
        idle();

        frontView.open();
        idle();
        assertTrue(frontView.isOpen());
        assertEquals("A's entry went with the camera", 1, OpenCameras.countHolders());

        backView.close();
        idle();
        assertTrue(frontView.isOpen());
        assertEquals(1, OpenCameras.countHolders());
    }

    /** One camera at a time, so the other lens is never promised, whatever the device lists. */
    @Test
    @Config(sdk = 37, shadows = ShadowConcurrentCameraManager.class)
    public void theOtherLensIsNeverPromised() {
        FakeCamera2.addBackAndFrontCameras(RuntimeEnvironment.getApplication());
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);
        try {
            assertFalse(backView.canStreamWith(CameraView.LensFacing.FRONT));
            assertFalse(frontView.canStreamWith(CameraView.LensFacing.BACK));
        } finally {
            // Robolectric runs no resetter for a shadow named in a test's own @Config.
            ShadowConcurrentCameraManager.reset();
        }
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
