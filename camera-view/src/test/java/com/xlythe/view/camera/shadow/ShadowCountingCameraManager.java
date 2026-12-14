package com.xlythe.view.camera.shadow;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;

import androidx.annotation.NonNull;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowCameraManager;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counts the characteristics read from the camera service, which a device answers with a binder
 * call each time.
 */
@Implements(CameraManager.class)
public class ShadowCountingCameraManager extends ShadowCameraManager {
    /** How many times any camera's characteristics were read since the last {@link #reset}. */
    private static final AtomicInteger sReads = new AtomicInteger();

    /**
     * Starts the count again. Robolectric runs no resetter for a shadow named in a test's own
     * {@code @Config}.
     */
    public static void reset() {
        sReads.set(0);
    }

    /** How many times any camera's characteristics were read since the last {@link #reset}. */
    public static int reads() {
        return sReads.get();
    }

    @Implementation
    @NonNull
    @Override
    protected CameraCharacteristics getCameraCharacteristics(@NonNull String cameraId) {
        sReads.incrementAndGet();
        return super.getCameraCharacteristics(cameraId);
    }
}
