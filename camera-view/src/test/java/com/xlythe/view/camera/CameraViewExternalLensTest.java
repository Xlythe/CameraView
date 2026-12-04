package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraManager;
import android.os.Bundle;
import android.os.Parcelable;

import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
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
import org.robolectric.shadows.ShadowLooper;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A camera plugged into the device, a USB webcam, as {@link CameraView.LensFacing#EXTERNAL}: picked
 * when asked for, left when unplugged, gone back to when plugged in again, and reported.
 *
 * <p>The cameras are Robolectric's stand-in for the camera service, through the Camera2 backend,
 * and plugging one in or out is the service adding or removing it, which is what the external
 * camera HAL does as a USB camera comes and goes.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAnnouncingCameraManager.class,
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class})
public class CameraViewExternalLensTest {
    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    /** How many times the app heard the cameras change. */
    private final AtomicInteger camerasChanged = new AtomicInteger();

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
            @Override public void onCameraOpened() {}

            @Override public void onCameraClosed() {}

            @Override public void onCamerasChanged() {
                camerasChanged.incrementAndGet();
            }
        });
    }

    @After
    public void tearDown() {
        cameraView.close();
        idle();
        cameraView.release();
    }

    @Test
    public void withNothingPluggedInThereIsNoExternalCamera() {
        assertFalse(cameraView.hasCamera(CameraView.LensFacing.EXTERNAL));
        assertTrue(cameraView.hasCamera(CameraView.LensFacing.BACK));
        assertTrue(cameraView.hasCamera(CameraView.LensFacing.FRONT));

        open();
        cameraView.setLensFacing(CameraView.LensFacing.EXTERNAL);
        idle();

        assertEquals("a lens that is not there is ignored",
                CameraView.LensFacing.BACK, cameraView.getLensFacing());
        assertTrue(cameraView.isOpen());
    }

    @Test
    public void aPluggedInCameraCanBePicked() {
        FakeCamera2.plugInUsbCamera(context);
        open();

        assertTrue(cameraView.hasCamera(CameraView.LensFacing.EXTERNAL));
        assertEquals("a built-in camera is still the default",
                CameraView.LensFacing.BACK, cameraView.getLensFacing());

        cameraView.setLensFacing(CameraView.LensFacing.EXTERNAL);
        idle();

        assertEquals(CameraView.LensFacing.EXTERNAL, cameraView.getLensFacing());
        assertFalse("an external camera is not mirrored as a front one is",
                cameraView.isUsingFrontFacingCamera());
        assertTrue(cameraView.isOpen());

        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        idle();
        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
    }

    @Test
    public void pluggingACameraInWhileOpenIsReported() {
        open();
        assertEquals(0, camerasChanged.get());

        FakeCamera2.plugInUsbCamera(context);
        idle();

        assertEquals(1, camerasChanged.get());
        assertTrue(cameraView.hasCamera(CameraView.LensFacing.EXTERNAL));
        assertEquals("nobody asked for it, so the camera stays as it was",
                CameraView.LensFacing.BACK, cameraView.getLensFacing());
    }

    @Test
    public void unpluggingTheCameraInUseFallsBackToTheBackCamera() {
        FakeCamera2.plugInUsbCamera(context);
        open();
        cameraView.setLensFacing(CameraView.LensFacing.EXTERNAL);
        idle();

        FakeCamera2.unplugUsbCamera(context);
        // The camera device in use hears it is gone, as a USB camera's does when it is pulled.
        ShadowCameraManager manager = Shadow.extract(context.getSystemService(CameraManager.class));
        manager.triggerDisconnect();
        idle();

        assertEquals(1, camerasChanged.get());
        assertFalse(cameraView.hasCamera(CameraView.LensFacing.EXTERNAL));
        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());
        assertTrue("the camera stays open, on another lens", cameraView.isOpen());
    }

    @Test
    public void theCameraAskedForIsTakenUpAgainWhenPluggedBackIn() {
        FakeCamera2.plugInUsbCamera(context);
        open();
        cameraView.setLensFacing(CameraView.LensFacing.EXTERNAL);
        idle();
        FakeCamera2.unplugUsbCamera(context);
        ((ShadowCameraManager) Shadow.extract(context.getSystemService(CameraManager.class)))
                .triggerDisconnect();
        idle();
        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());

        FakeCamera2.plugInUsbCamera(context);
        idle();

        assertEquals(2, camerasChanged.get());
        assertEquals(CameraView.LensFacing.EXTERNAL, cameraView.getLensFacing());
        assertTrue(cameraView.isOpen());
    }

    @Test
    public void aCameraAskedForBeforeItIsPluggedInIsTakenUpWhenItIs() {
        open();
        cameraView.setLensFacing(CameraView.LensFacing.EXTERNAL);
        idle();
        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());

        FakeCamera2.plugInUsbCamera(context);
        idle();

        assertEquals(CameraView.LensFacing.EXTERNAL, cameraView.getLensFacing());
    }

    @Test
    public void afterAToggleAPluggedInCameraIsNotTakenUp() {
        open();
        cameraView.setLensFacing(CameraView.LensFacing.EXTERNAL);
        idle();
        cameraView.toggleCamera();
        idle();
        CameraView.LensFacing toggled = cameraView.getLensFacing();

        FakeCamera2.plugInUsbCamera(context);
        idle();

        assertEquals("the toggle was the later choice", toggled, cameraView.getLensFacing());
    }

    /**
     * The camera service calls back as any app opens or closes a camera, and with every camera
     * there is as a callback is registered. None of that changes which cameras there are.
     */
    @Test
    public void aCameraBusyOrFreeIsNotAChange() throws Exception {
        open();
        assertEquals("the cameras announced on registering are not news", 0, camerasChanged.get());

        for (CameraManager.AvailabilityCallback callback : registeredCallbacks()) {
            callback.onCameraUnavailable(FakeCamera2.FRONT_ID);
            callback.onCameraAvailable(FakeCamera2.FRONT_ID);
        }
        idle();

        assertEquals(0, camerasChanged.get());
    }

    @Test
    public void nothingIsWatchedWhileClosed() {
        open();
        cameraView.close();
        idle();

        FakeCamera2.plugInUsbCamera(context);
        idle();

        assertEquals(0, camerasChanged.get());
    }

    @Test
    public void anExternalLensOutlivesARecreation() {
        FakeCamera2.plugInUsbCamera(context);
        open();
        cameraView.setLensFacing(CameraView.LensFacing.EXTERNAL);
        idle();

        Parcelable state = cameraView.onSaveInstanceState();
        assertEquals(CameraView.LensFacing.EXTERNAL.ordinal(),
                ((Bundle) state).getInt("lens_facing"));
        cameraView.close();
        idle();

        FakeCamera2.TestCameraView recreated = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        try {
            recreated.onRestoreInstanceState(state);
            assertEquals(CameraView.LensFacing.EXTERNAL, recreated.getLensFacing());
        } finally {
            recreated.release();
        }
    }

    /** The availability callbacks the camera service holds, as the platform would call them. */
    @SuppressWarnings("unchecked")
    private static Set<CameraManager.AvailabilityCallback> registeredCallbacks() throws Exception {
        Field field = ShadowCameraManager.class.getDeclaredField("registeredCallbacks");
        field.setAccessible(true);
        return new HashSet<>((Set<CameraManager.AvailabilityCallback>) field.get(null));
    }

    private void open() {
        cameraView.open();
        idle();
        assertTrue("the camera should be open", cameraView.isOpen());
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
