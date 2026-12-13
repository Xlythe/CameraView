package com.xlythe.view.camera.v2;

import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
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
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Closes camera devices, and the camera sessions a new session replaces, one after another on a
 * thread of their own, so that nothing on the main thread waits for one.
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

    /**
     * The thread replacement sessions are asked for on, one at a time. It is not the closing
     * thread: once an abort has timed out the next session goes ahead, and a vendor abort that
     * never returns would hold the closing thread, and every session after it, for good.
     */
    private static final Executor CONFIGURATION = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "CameraView-Configure");
        thread.setDaemon(true);
        return thread;
    });

    /** Asks for a session on the configuring thread, after any asked for before it. */
    @AnyThread
    static void configure(@NonNull Runnable request) {
        CONFIGURATION.execute(request);
    }

    /** Waits up to 5 s for every session asked for so far to have been asked for. */
    @VisibleForTesting
    static void awaitConfigurationForTesting() {
        CountDownLatch done = new CountDownLatch(1);
        configure(done::countDown);
        try {
            done.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Closes a device on the closing thread, after any closed before it, and returns at once. */
    @AnyThread
    static void close(@NonNull CameraDevice device) {
        handler().post(() -> closeNow(device));
    }

    /**
     * Stops a camera session's captures and closes it on the closing thread, after anything handed
     * over before it, then runs {@code then} there. A device handed over afterwards closes after
     * it. Returns at once.
     *
     * @param session the camera session, or null for none, which runs {@code then} in turn
     * @param abort whether to abort the captures under way rather than let them finish
     */
    @AnyThread
    static void retire(@Nullable CameraCaptureSession session, boolean abort,
            @NonNull Runnable then) {
        handler().post(() -> {
            if (session != null) {
                retireNow(session, abort);
            }
            then.run();
        });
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

    /**
     * Stops a camera session, logging rather than throwing at each step, so a session the device
     * has already let go of still closes.
     */
    @WorkerThread
    private static void retireNow(@NonNull CameraCaptureSession session, boolean abort) {
        try {
            session.stopRepeating();
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "Failed to stop a closing session's repeating request", e);
        }
        if (abort) {
            try {
                session.abortCaptures();
            } catch (CameraAccessException | RuntimeException e) {
                Log.e(TAG, "Failed to abort captures", e);
            }
        }
        try {
            session.close();
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to close Camera2 capture session", e);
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
