package com.xlythe.view.camera.shadow;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Handler;

import androidx.annotation.NonNull;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A camera service whose cameras another client holds until a test lets them go.
 *
 * <p>While they are held, an open is refused as the camera service refuses one for a camera in
 * use, with {@link CameraAccessException#CAMERA_IN_USE}. Letting go announces every camera
 * available again, as the service does when the other client closes it, and opens go through.</p>
 *
 * <p>Extends the shadow CameraX needs to find its cameras at all. Its state is static, as the
 * camera service's is, and Robolectric runs no resetter for a shadow named in a test's own
 * {@code @Config}, so a test calls {@link #reset} itself.</p>
 */
@Implements(CameraManager.class)
public class ShadowHeldCameraManager extends ShadowAnnouncingCameraManager {
    /** Whether another client holds every camera. Read on CameraX's threads. */
    private static volatile boolean sHeld;
    /** How many opens have been refused. */
    private static final AtomicInteger sRefusals = new AtomicInteger();
    /**
     * The availability callbacks registered and not yet unregistered, each with where it is
     * called, which {@link #letGo} tells. Robolectric's own announcement is private.
     */
    private static final Map<CameraManager.AvailabilityCallback, Executor> sCallbacks =
            new ConcurrentHashMap<>();

    /** The camera service this shadow opens through when nothing holds the camera. */
    @RealObject private CameraManager realManager;

    /** Lets every camera be opened again, and forgets the refusals counted so far. */
    public static void reset() {
        sHeld = false;
        sRefusals.set(0);
        sCallbacks.clear();
    }

    /** Has another client hold every camera, so each open is refused until {@link #letGo}. */
    public static void hold() {
        sHeld = true;
    }

    /** How many opens have been refused. */
    public static int refusals() {
        return sRefusals.get();
    }

    /**
     * Has the other client close every camera: opens go through, and every camera is announced
     * available to whoever listens.
     */
    public static void letGo(@NonNull Context context) throws CameraAccessException {
        sHeld = false;
        CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        for (String cameraId : manager.getCameraIdList()) {
            for (Map.Entry<CameraManager.AvailabilityCallback, Executor> registered
                    : sCallbacks.entrySet()) {
                registered.getValue().execute(
                        () -> registered.getKey().onCameraAvailable(cameraId));
            }
        }
    }

    @Override
    @Implementation
    protected void registerAvailabilityCallback(
            CameraManager.AvailabilityCallback callback, Handler handler) {
        super.registerAvailabilityCallback(callback, handler);
        sCallbacks.put(callback, handler == null ? Runnable::run : handler::post);
    }

    @Override
    @Implementation
    protected void registerAvailabilityCallback(
            Executor executor, CameraManager.AvailabilityCallback callback) {
        super.registerAvailabilityCallback(executor, callback);
        sCallbacks.put(callback, executor);
    }

    @Override
    @Implementation
    protected void unregisterAvailabilityCallback(CameraManager.AvailabilityCallback callback) {
        sCallbacks.remove(callback);
        super.unregisterAvailabilityCallback(callback);
    }

    @Implementation(minSdk = Build.VERSION_CODES.P)
    protected void openCamera(String cameraId, Executor executor,
            CameraDevice.StateCallback callback) throws CameraAccessException {
        if (sHeld) {
            sRefusals.incrementAndGet();
            throw new CameraAccessException(CameraAccessException.CAMERA_IN_USE,
                    "Camera " + cameraId + " is held by another client");
        }
        reflector(CameraManagerReflector.class, realManager)
                .openCamera(cameraId, executor, callback);
    }

    /** Reaches the real {@link CameraManager#openCamera}, past this shadow. */
    @ForType(CameraManager.class)
    private interface CameraManagerReflector {
        @Direct
        void openCamera(String cameraId, Executor executor, CameraDevice.StateCallback callback)
                throws CameraAccessException;
    }
}
