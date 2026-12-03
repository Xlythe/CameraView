package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.Looper;

import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A camera device whose {@code close()} blocks, as one does when its HAL has stalled, never holds
 * up the main thread: it is closed on a thread of its own, and nothing waits for it (#238).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class Camera2DeviceCloseTest {
    /** How long the device's close blocks unless it is let go first. */
    private static final long BLOCK_MILLIS = 3_000;
    /** How long the main thread may take over a close, far short of the block. */
    private static final long MAIN_THREAD_BUDGET_MILLIS = 1_000;

    private CameraManager cameraManager;
    private Camera2Module module;
    /** Lets the device's close return. */
    private final CountDownLatch release = new CountDownLatch(1);
    /** Counted down once the device's close has been called. */
    private final CountDownLatch closeCalled = new CountDownLatch(1);
    /** The thread the device was closed on. */
    private final AtomicReference<Thread> closedOn = new AtomicReference<>();
    private CameraDevice device;

    @Before
    public void setUp() throws Exception {
        cameraManager = Mockito.mock(CameraManager.class);
        CameraCharacteristics back = Mockito.mock(CameraCharacteristics.class);
        Mockito.when(cameraManager.getCameraIdList()).thenReturn(new String[] {"back"});
        Mockito.when(cameraManager.getCameraCharacteristics("back")).thenReturn(back);
        Mockito.when(back.get(CameraCharacteristics.LENS_FACING))
                .thenReturn(CameraCharacteristics.LENS_FACING_BACK);
        Context context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override
            public Object getSystemService(String name) {
                return Context.CAMERA_SERVICE.equals(name)
                        ? cameraManager : super.getSystemService(name);
            }
        };
        module = new Camera2Module(new CameraView(context));
        device = Mockito.mock(CameraDevice.class);
        Mockito.doAnswer(invocation -> {
            closedOn.set(Thread.currentThread());
            closeCalled.countDown();
            release.await(BLOCK_MILLIS, TimeUnit.MILLISECONDS);
            return null;
        }).when(device).close();
    }

    @After
    public void letTheDeviceGo() {
        release.countDown();
    }

    /** Closing the camera returns at once, with the device closing elsewhere. */
    @Test
    public void closingTheCameraDoesNotWaitForTheDevice() throws Exception {
        module.open();
        setDevice(device);

        long started = System.nanoTime();
        module.close();

        assertReturnedPromptly(started);
        assertTheMainLooperRuns();
        assertClosedOffTheMainThread();
    }

    /**
     * The recovery from a device that failed closes it the same way, and still opens the camera
     * again on the main thread.
     */
    @Test
    public void aFailedDeviceIsClosedOffTheMainThread() throws Exception {
        CameraDevice.StateCallback callback = openAndCaptureCallback();
        setDevice(device);

        long started = System.nanoTime();
        callback.onError(device, CameraDevice.StateCallback.ERROR_CAMERA_DEVICE);

        assertReturnedPromptly(started);
        assertTheMainLooperRuns();
        assertClosedOffTheMainThread();
        Mockito.verify(cameraManager, Mockito.times(2)).openCamera(eq("back"),
                any(CameraDevice.StateCallback.class), any(Handler.class));
        module.close();
    }

    /** A device that opens after the camera was closed is closed off the main thread too. */
    @Test
    public void aDeviceThatOpensTooLateIsClosedOffTheMainThread() throws Exception {
        CameraDevice.StateCallback callback = openAndCaptureCallback();
        module.close();

        long started = System.nanoTime();
        callback.onOpened(device);

        assertReturnedPromptly(started);
        assertTheMainLooperRuns();
        assertClosedOffTheMainThread();
    }

    /** Opens the camera and returns the callback it was opened with. */
    private CameraDevice.StateCallback openAndCaptureCallback() throws Exception {
        module.open();
        ArgumentCaptor<CameraDevice.StateCallback> callback =
                ArgumentCaptor.forClass(CameraDevice.StateCallback.class);
        Mockito.verify(cameraManager).openCamera(eq("back"), callback.capture(),
                any(Handler.class));
        return callback.getValue();
    }

    private void setDevice(CameraDevice cameraDevice) throws Exception {
        Field field = Camera2Module.class.getDeclaredField("mCameraDevice");
        field.setAccessible(true);
        field.set(module, cameraDevice);
    }

    /**
     * The main thread was back within the budget, on the wall clock: Robolectric's SystemClock
     * stands still while a thread blocks.
     */
    private static void assertReturnedPromptly(long startedNanos) {
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        assertTrue("the main thread waited " + took + "ms for the device",
                took < MAIN_THREAD_BUDGET_MILLIS);
    }

    /** Something posted to the main thread runs, while the device is still closing. */
    private void assertTheMainLooperRuns() {
        AtomicBoolean ran = new AtomicBoolean();
        new Handler(Looper.getMainLooper()).post(() -> ran.set(true));
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("the main looper is held up", ran.get());
    }

    private void assertClosedOffTheMainThread() throws InterruptedException {
        assertTrue("the device was never closed", closeCalled.await(5, TimeUnit.SECONDS));
        assertNotEquals("closed on the main thread", Looper.getMainLooper().getThread(),
                closedOn.get());
    }
}
