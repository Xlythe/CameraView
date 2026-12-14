package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.Looper;

import com.xlythe.view.camera.BusyCameraRetry;
import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraStateRecorder;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mockito;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;

/**
 * When a Camera2 view tells its listener that the preview started, and that the camera failed.
 *
 * <p>The preview is told started by the first frame that reaches the view after the camera opens
 * or changes lens, which here is the frame the shadowed TextureView is handed.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
public class Camera2StateListenerTest {
    /** The application, which holds the camera permission. */
    private Application context;
    /** The view under test, on Camera2. */
    private FakeCamera2.TestCameraView cameraView;
    /** What the view tells its listener. */
    private final CameraStateRecorder states = new CameraStateRecorder();

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA);
        FakeCamera2.addBackAndFrontCameras(context);
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        assertEquals(CameraView.Backend.CAMERA2, cameraView.getBackend());
        cameraView.setOnCameraStateChangedListener(states);
    }

    @After
    public void tearDown() {
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    /** The first frame after the camera opens is told once, after the open. */
    @Test
    public void theFirstFrameIsToldOnce() {
        cameraView.open();
        FakeCamera2.idleMainLooper();
        assertTrue(cameraView.isOpen());
        assertEquals("no frame has reached the view", 0, states.previewStarts());

        CameraStateRecorder.showFrame(cameraView);
        CameraStateRecorder.showFrame(cameraView);
        CameraStateRecorder.showFrame(cameraView);

        assertEquals(Arrays.asList("opened", "preview"), states.events());
    }

    /** A frame from the other lens, after a switch, is told again. */
    @Test
    public void aLensSwitchIsToldAgain() {
        cameraView.open();
        FakeCamera2.idleMainLooper();
        CameraStateRecorder.showFrame(cameraView);

        cameraView.toggleCamera();
        FakeCamera2.idleMainLooper();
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
        FakeCamera2.idleMainLooper();
        CameraStateRecorder.showFrame(cameraView);
        cameraView.close();
        FakeCamera2.idleMainLooper();
        CameraStateRecorder.showFrame(cameraView);

        cameraView.open();
        FakeCamera2.idleMainLooper();
        CameraStateRecorder.showFrame(cameraView);

        assertEquals(Arrays.asList("opened", "preview", "closed", "opened", "preview"),
                states.events());
    }

    /**
     * A camera another app holds past the retry window is told once as busy, and its preview
     * never starts.
     */
    @Test
    public void aCameraHeldElsewhereIsToldBusyOnce() throws Exception {
        CameraManager cameraManager = Mockito.mock(CameraManager.class);
        CameraCharacteristics back = Mockito.mock(CameraCharacteristics.class);
        Mockito.when(cameraManager.getCameraIdList()).thenReturn(new String[] {"back"});
        Mockito.when(cameraManager.getCameraCharacteristics("back")).thenReturn(back);
        Mockito.when(back.get(CameraCharacteristics.LENS_FACING))
                .thenReturn(CameraCharacteristics.LENS_FACING_BACK);
        Mockito.doThrow(new CameraAccessException(CameraAccessException.CAMERA_IN_USE))
                .when(cameraManager).openCamera(
                        eq("back"), any(CameraDevice.StateCallback.class), any(Handler.class));
        Context cameraContext = new ContextWrapper(context) {
            @Override
            public Object getSystemService(String name) {
                return Context.CAMERA_SERVICE.equals(name)
                        ? cameraManager : super.getSystemService(name);
            }
        };
        FakeCamera2.TestCameraView busyView = new FakeCamera2.TestCameraView(cameraContext);
        busyView.layout(0, 0, 1080, 1920);
        CameraStateRecorder busy = new CameraStateRecorder();
        busyView.setOnCameraStateChangedListener(busy);
        try {
            busyView.open();
            FakeCamera2.idleMainLooper();
            assertEquals("still trying", Collections.emptyList(), busy.events());

            shadowOf(Looper.getMainLooper())
                    .idleFor(Duration.ofMillis(2 * BusyCameraRetry.WINDOW_MILLIS));

            assertFalse(busyView.isOpen());
            assertEquals(Collections.singletonList("error"), busy.events());
            assertTrue(busy.errors().get(0) instanceof CameraError.CameraBusy);
        } finally {
            busyView.close();
            FakeCamera2.idleMainLooper();
            busyView.release();
        }
    }
}
