package com.xlythe.view.camera.v2;

import android.hardware.camera2.CameraDevice;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Closes camera devices one after another on a thread of their own, so that nothing on the main
 * thread waits for one.
 *
 * <p>{@link CameraDevice#close} returns only once the camera service has torn the device down,
 * which takes as long as the HAL does. A HAL that has stalled may never finish, and a close on
 * the main thread then ends in an ANR. The device still reports {@code onClosed} on the handler
 * it was opened with, so whoever waits for that hears of it as before.</p>
 */
@RequiresApi(21)
final class DeviceCloser {
    private static final String TAG = "DeviceCloser";

    /** The closing thread's handler, or null until the first device is closed. */
    @GuardedBy("DeviceCloser.class")
    @Nullable
    private static Handler sHandler;

    private DeviceCloser() {}

    /** Closes a device on the closing thread, after any closed before it, and returns at once. */
    @AnyThread
    static void close(@NonNull CameraDevice device) {
        handler().post(() -> closeNow(device));
    }

    /**
     * Waits, for a while, until every device handed over so far has been closed; used only by
     * tests, which then see each device's onClosed on the main looper.
     */
    @VisibleForTesting
    static void awaitIdleForTesting() {
        CountDownLatch done = new CountDownLatch(1);
        handler().post(done::countDown);
        try {
            done.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Closes a device, logging rather than throwing if it will not close. */
    @WorkerThread
    private static void closeNow(@NonNull CameraDevice device) {
        try {
            device.close();
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to close Camera2 device", e);
        }
    }

    /** The closing thread's handler, starting the thread the first time. */
    @AnyThread
    @NonNull
    private static synchronized Handler handler() {
        if (sHandler == null) {
            HandlerThread thread = new HandlerThread("CameraViewDeviceCloser");
            thread.start();
            sHandler = new Handler(thread.getLooper());
        }
        return sHandler;
    }
}
