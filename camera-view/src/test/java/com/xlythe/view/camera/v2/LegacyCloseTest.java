package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Closing a LEGACY camera, and opening one straight after a close before API 23 (#456).
 *
 * <p>A LEGACY camera's shim draws every request into the session's surfaces itself, so a session
 * is aborted before it closes, as a session swap aborts it, or the shim draws into surfaces
 * already released. Before API 23 the camera service refuses a second client of a camera still
 * closing, so an open after a close waits for the device's onClosed.</p>
 *
 * <p>The camera service is a mock, and the open device and its session are mocks set on the
 * backend, so the order of what is called on them can be checked. Robolectric runs no API level
 * below 24, so the tests before API 23 set the version the backend reads, just for the close and
 * open they check.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class LegacyCloseTest {
    /** The camera service. */
    private CameraManager cameraManager;
    /** The back camera's characteristics, whose hardware level each test sets. */
    private CameraCharacteristics back;
    /** The front camera's characteristics, LEGACY like the back's unless a test says otherwise. */
    private CameraCharacteristics front;
    /** The backend under test. */
    private Camera2Module module;
    /** The back camera's open device. */
    private CameraDevice device;
    /** The device's capture session. */
    private CameraCaptureSession captureSession;
    /** The backend's session, which owns the surfaces the capture session draws into. */
    private Camera2Module.Session session;
    /** The API level Robolectric runs, put back after a test that pretends to run another. */
    private int sdkInt;

    @Before
    public void setUp() throws Exception {
        sdkInt = Build.VERSION.SDK_INT;
        cameraManager = Mockito.mock(CameraManager.class);
        back = Mockito.mock(CameraCharacteristics.class);
        front = Mockito.mock(CameraCharacteristics.class);
        Mockito.when(cameraManager.getCameraIdList()).thenReturn(new String[] {"back", "front"});
        Mockito.when(cameraManager.getCameraCharacteristics("back")).thenReturn(back);
        Mockito.when(cameraManager.getCameraCharacteristics("front")).thenReturn(front);
        Mockito.when(back.get(CameraCharacteristics.LENS_FACING))
                .thenReturn(CameraCharacteristics.LENS_FACING_BACK);
        Mockito.when(front.get(CameraCharacteristics.LENS_FACING))
                .thenReturn(CameraCharacteristics.LENS_FACING_FRONT);
        setLevel(back, CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY);
        setLevel(front, CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY);
        Context context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override
            public Object getSystemService(String name) {
                return Context.CAMERA_SERVICE.equals(name)
                        ? cameraManager : super.getSystemService(name);
            }
        };
        module = new Camera2Module(new CameraView(context));
        device = Mockito.mock(CameraDevice.class);
        Mockito.when(device.getId()).thenReturn("back");
        captureSession = Mockito.mock(CameraCaptureSession.class);
        session = Mockito.mock(Camera2Module.Session.class);
    }

    @After
    public void tearDown() {
        module.close();
        DeviceCloser.awaitIdleForTesting();
        idle();
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", sdkInt);
    }

    /** A LEGACY session stops drawing before its surfaces are released and its device closes. */
    @Test
    public void aLegacySessionIsAbortedBeforeItCloses() throws Exception {
        openWithSession();

        module.close();
        DeviceCloser.awaitIdleForTesting();

        InOrder order = Mockito.inOrder(captureSession, session, device);
        order.verify(captureSession).stopRepeating();
        order.verify(captureSession).abortCaptures();
        order.verify(captureSession).close();
        order.verify(session).close();
        order.verify(device).close();
    }

    /**
     * A lens switch closes the LEGACY camera the same way, and opens the other once the first
     * reports onClosed.
     */
    @Test
    public void aLegacyLensSwitchAbortsTheSessionAndWaitsForTheDevice() throws Exception {
        CameraDevice.StateCallback callback = openWithSession();

        module.toggleCamera();
        DeviceCloser.awaitIdleForTesting();

        InOrder order = Mockito.inOrder(captureSession, session, device);
        order.verify(captureSession).abortCaptures();
        order.verify(captureSession).close();
        order.verify(session).close();
        order.verify(device).close();
        verifyOpens("front", 0);
        callback.onClosed(device);
        verifyOpens("front", 1);
    }

    /** Any other camera closes its session as it always has, letting queued requests finish. */
    @Test
    public void aFullSessionIsClosedWithoutAborting() throws Exception {
        setLevel(back, CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);
        openWithSession();

        module.close();

        Mockito.verify(captureSession, Mockito.never()).abortCaptures();
        Mockito.verify(captureSession, Mockito.never()).stopRepeating();
        Mockito.verify(captureSession).close();
        Mockito.verify(session).close();
    }

    /**
     * A LEGACY camera on a phone whose camera crashes when captures are aborted closes as it did,
     * as it swaps sessions without aborting.
     */
    @Test
    public void aLegacyCameraOnAPhoneWhereAbortingCrashesClosesWithoutAborting() throws Exception {
        ShadowBuild.setManufacturer("Tecno");
        openWithSession();

        module.close();

        Mockito.verify(captureSession, Mockito.never()).abortCaptures();
        Mockito.verify(captureSession).close();
    }

    /** A camera that cannot say its level is closed as any other camera is. */
    @Test
    public void aCameraWithNoLevelIsClosedWithoutAborting() throws Exception {
        setLevel(back, null);
        openWithSession();

        module.close();

        Mockito.verify(captureSession, Mockito.never()).abortCaptures();
        Mockito.verify(captureSession).close();
    }

    /**
     * The view a LEGACY camera showed in keeps its texture until the camera reports onClosed,
     * since the shim may be drawing a last frame into it.
     */
    @Test
    public void aLegacyCameraLetsItsViewGoOnceClosed() throws Exception {
        CameraDevice.StateCallback callback = openWithSession();
        module.close();
        AtomicBoolean letGo = new AtomicBoolean();

        module.runOnceClosed(() -> letGo.set(true));
        idle();
        assertFalse(letGo.get());

        callback.onClosed(device);
        assertTrue(letGo.get());
    }

    /** A LEGACY camera that never reports closing lets its view go after a while anyway. */
    @Test
    public void aLegacyCameraThatNeverClosesLetsItsViewGoAnyway() throws Exception {
        openWithSession();
        module.close();
        AtomicBoolean letGo = new AtomicBoolean();
        long timeout = ReflectionHelpers.getStaticField(Camera2Module.class,
                "CLOSE_WAIT_TIMEOUT_MILLIS");

        module.runOnceClosed(() -> letGo.set(true));
        idleFor(timeout - 1);
        assertFalse(letGo.get());

        idleFor(1);
        assertTrue(letGo.get());
    }

    /** Any other camera lets its view go as it closes, as it always has. */
    @Test
    public void aFullCameraLetsItsViewGoAtOnce() throws Exception {
        setLevel(back, CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);
        openWithSession();
        module.close();
        AtomicBoolean letGo = new AtomicBoolean();

        module.runOnceClosed(() -> letGo.set(true));

        assertTrue(letGo.get());
    }

    /** Before API 23, an open straight after a close waits for the device to close. */
    @Test
    public void beforeApi23AnOpenAfterACloseWaitsForTheDevice() throws Exception {
        CameraDevice.StateCallback callback = openWithSession();
        runAtApi(22);
        module.close();

        module.open();
        idle();
        verifyOpens("back", 1);

        callback.onClosed(device);
        verifyOpens("back", 2);
    }

    /** A device already closed holds nothing up. */
    @Test
    public void beforeApi23AnOpenAfterTheDeviceClosedGoesStraightToTheCamera() throws Exception {
        CameraDevice.StateCallback callback = openWithSession();
        runAtApi(22);
        module.close();
        callback.onClosed(device);

        module.open();

        verifyOpens("back", 2);
    }

    /** A device that never reports closing doesn't leave the camera opening forever. */
    @Test
    public void beforeApi23AnOpenWaitsForTheDeviceOnlySoLong() throws Exception {
        openWithSession();
        runAtApi(22);
        module.close();
        long timeout = ReflectionHelpers.getStaticField(Camera2Module.class,
                "CLOSE_WAIT_TIMEOUT_MILLIS");

        module.open();
        idleFor(timeout - 1);
        verifyOpens("back", 1);

        idleFor(1);
        verifyOpens("back", 2);
    }

    /** A close while the open waits calls it off, both its onClosed and its timeout. */
    @Test
    public void beforeApi23ACloseWhileWaitingCallsTheOpenOff() throws Exception {
        CameraDevice.StateCallback callback = openWithSession();
        runAtApi(22);
        module.close();
        module.open();

        module.close();
        callback.onClosed(device);
        idleFor(ReflectionHelpers.<Long>getStaticField(Camera2Module.class,
                "CLOSE_WAIT_TIMEOUT_MILLIS"));

        verifyOpens("back", 1);
    }

    /** From API 23 the camera service evicts the closing client, so nothing waits for it. */
    @Test
    public void fromApi23AnOpenAfterACloseGoesStraightToTheCamera() throws Exception {
        openWithSession();
        runAtApi(23);
        module.close();

        module.open();

        verifyOpens("back", 2);
    }

    /** And on the API level Robolectric runs. */
    @Test
    @Config(sdk = {29, 37})
    public void anOpenAfterACloseGoesStraightToTheCamera() throws Exception {
        openWithSession();
        module.close();

        module.open();

        verifyOpens("back", 2);
    }

    /**
     * Opens the back camera and sets the mock device, capture session and session on the backend
     * as an open camera's, returning the callback the camera was opened with.
     */
    private CameraDevice.StateCallback openWithSession() throws Exception {
        ArgumentCaptor<CameraDevice.StateCallback> callback =
                ArgumentCaptor.forClass(CameraDevice.StateCallback.class);
        module.open();
        Mockito.verify(cameraManager).openCamera(eq("back"), callback.capture(),
                any(Handler.class));
        ReflectionHelpers.setField(module, "mCameraDevice", device);
        ReflectionHelpers.setField(module, "mCaptureSession", captureSession);
        ReflectionHelpers.setField(module, "mActiveSession", session);
        return callback.getValue();
    }

    /** Has the backend read an API level from here on, until the test ends. */
    private static void runAtApi(int sdkInt) {
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", sdkInt);
    }

    private void verifyOpens(String cameraId, int times) throws Exception {
        Mockito.verify(cameraManager, Mockito.times(times)).openCamera(eq(cameraId),
                any(CameraDevice.StateCallback.class), any(Handler.class));
    }

    private static void setLevel(CameraCharacteristics characteristics, Integer level) {
        Mockito.when(characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))
                .thenReturn(level);
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void idleFor(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }
}
