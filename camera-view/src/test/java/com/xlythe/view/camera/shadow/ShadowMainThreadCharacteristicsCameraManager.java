package com.xlythe.view.camera.shadow;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Looper;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.ArrayList;
import java.util.List;

/**
 * A camera manager that notes each time CameraView asks it for a camera's characteristics on the
 * main thread.
 *
 * <p>On a device that is a binder call to the camera service, which a busy or paused camera HAL
 * holds for seconds, so the main thread can't make it. CameraX asks for them too, on threads of
 * its own; only the calls CameraView's own code makes are noted. Its state is static: call
 * {@link #reset()} before each test.</p>
 */
@Implements(CameraManager.class)
public class ShadowMainThreadCharacteristicsCameraManager extends ShadowAnnouncingCameraManager {
    /** For each call noted, the camera asked about and the CameraView frame that asked. */
    private static final List<String> sMainThreadCalls = new ArrayList<>();

    /** Forgets the calls noted. */
    public static void reset() {
        synchronized (sMainThreadCalls) {
            sMainThreadCalls.clear();
        }
    }

    /** The calls CameraView made on the main thread, each as the camera id and the caller. */
    public static List<String> mainThreadCalls() {
        synchronized (sMainThreadCalls) {
            return new ArrayList<>(sMainThreadCalls);
        }
    }

    @Implementation
    @Override
    protected CameraCharacteristics getCameraCharacteristics(String cameraId) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            String caller = cameraViewCaller();
            if (caller != null) {
                synchronized (sMainThreadCalls) {
                    sMainThreadCalls.add(cameraId + " from " + caller);
                }
            }
        }
        return super.getCameraCharacteristics(cameraId);
    }

    /** The first frame of CameraView's own code on the stack, or null if there is none. */
    private static String cameraViewCaller() {
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            String name = frame.getClassName();
            if (name.startsWith("com.xlythe.view.camera.")
                    && !name.startsWith("com.xlythe.view.camera.shadow.")) {
                return frame.toString();
            }
        }
        return null;
    }
}
