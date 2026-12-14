package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.hardware.Camera;
import android.os.Looper;

import com.xlythe.view.camera.BusyCameraRetry;
import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraStateRecorder;
import com.xlythe.view.camera.CameraView;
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

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;

/**
 * When a view on the old camera API tells its listener that the preview started, and that the
 * camera failed.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowAvailableTextureView.class, ShadowBusyCamera.class})
public class LegacyStateListenerTest {
    /** The view under test, on the old camera API. */
    private CameraView cameraView;
    /** What the view tells its listener. */
    private final CameraStateRecorder states = new CameraStateRecorder();

    @Before
    public void setUp() {
        ShadowBusyCamera.reset();
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA);
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);

        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = new CameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        assertEquals(CameraView.Backend.LEGACY, cameraView.getBackend());
        cameraView.setOnCameraStateChangedListener(states);
    }

    @After
    public void tearDown() {
        cameraView.close();
        idle();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    /** The first frame after the camera opens is told once, after the open. */
    @Test
    public void theFirstFrameIsToldOnce() {
        cameraView.open();
        idle();
        assertTrue(cameraView.isOpen());
        assertEquals("no frame has reached the view", 0, states.previewStarts());

        CameraStateRecorder.showFrame(cameraView);
        CameraStateRecorder.showFrame(cameraView);

        assertEquals(Arrays.asList("opened", "preview"), states.events());
    }

    /** A frame from the other lens, after a switch, is told again. */
    @Test
    public void aLensSwitchIsToldAgain() {
        cameraView.open();
        idle();
        CameraStateRecorder.showFrame(cameraView);

        cameraView.toggleCamera();
        idle();
        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
        assertEquals("the front lens has shown nothing yet", 1, states.previewStarts());
        CameraStateRecorder.showFrame(cameraView);
        CameraStateRecorder.showFrame(cameraView);

        assertEquals(2, states.previewStarts());
    }

    /** A camera closed and opened again is told again, once it shows a frame. */
    @Test
    public void reopeningIsToldAgain() {
        cameraView.open();
        idle();
        CameraStateRecorder.showFrame(cameraView);
        cameraView.close();
        idle();
        CameraStateRecorder.showFrame(cameraView);

        cameraView.open();
        idle();
        CameraStateRecorder.showFrame(cameraView);

        assertEquals(Arrays.asList("opened", "preview", "closed", "opened", "preview"),
                states.events());
    }

    /** A camera busy throughout the retry window is told once as busy. */
    @Test
    public void aCameraBusyThroughoutIsToldBusyOnce() {
        ShadowBusyCamera.refuseNextOpens(Integer.MAX_VALUE);

        cameraView.open();
        idle();
        assertEquals("still trying", Collections.emptyList(), states.events());
        idleFor(2 * BusyCameraRetry.WINDOW_MILLIS);
        CameraStateRecorder.showFrame(cameraView);

        assertFalse(cameraView.isOpen());
        assertEquals(Collections.singletonList("error"), states.events());
        assertTrue(states.errors().get(0) instanceof CameraError.CameraBusy);
    }

    /** A camera let go inside the window opens, and nothing is told of the refusals. */
    @Test
    public void aRetryThatWorksTellsNoError() {
        ShadowBusyCamera.refuseNextOpens(2);

        cameraView.open();
        idle();
        idleFor(BusyCameraRetry.WINDOW_MILLIS);
        CameraStateRecorder.showFrame(cameraView);

        assertTrue(cameraView.isOpen());
        assertEquals(Arrays.asList("opened", "preview"), states.events());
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

    private static void idleFor(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }
}
