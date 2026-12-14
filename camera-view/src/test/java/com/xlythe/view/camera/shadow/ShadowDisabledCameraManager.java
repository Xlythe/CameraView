package com.xlythe.view.camera.shadow;

import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.os.Handler;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowCameraManager;

/**
 * A camera manager whose cameras device policy has turned off: it lists them as the shipped
 * shadow does, and refuses every open as disabled, which the camera service does at once and for
 * good.
 */
@Implements(value = CameraManager.class, minSdk = 28)
public class ShadowDisabledCameraManager extends ShadowCameraManager {
    @Implementation
    protected void openCamera(@NonNull String cameraId,
            @NonNull CameraDevice.StateCallback callback, @Nullable Handler handler)
            throws CameraAccessException {
        throw new CameraAccessException(CameraAccessException.CAMERA_DISABLED);
    }
}
