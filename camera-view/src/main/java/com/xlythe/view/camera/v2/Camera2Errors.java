package com.xlythe.view.camera.v2;

import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CaptureFailure;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.xlythe.view.camera.CameraError;

/** Reads Camera2's own failure codes as the errors every backend reports. */
@RequiresApi(21)
final class Camera2Errors {
    private Camera2Errors() {}

    /** The error for a device that reported {@link CameraDevice.StateCallback#onError}. */
    @NonNull
    static CameraError fromDeviceError(int error) {
        String message = "The camera device reported error " + error;
        switch (error) {
            case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE:
            case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE:
                return new CameraError.CameraBusy(message);
            case CameraDevice.StateCallback.ERROR_CAMERA_DEVICE:
            case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE:
                return new CameraError.CameraDisconnected(message);
            default:
                return new CameraError.Unknown(message);
        }
    }

    /** The error for a capture the camera reported failed. */
    @NonNull
    static CameraError fromCaptureFailure(@Nullable CaptureFailure failure) {
        if (failure != null && failure.getReason() == CaptureFailure.REASON_FLUSHED) {
            // Flushed: the session was torn down, or a newer request aborted this one.
            return new CameraError.Cancelled("The camera flushed the capture");
        }
        return new CameraError.Unknown("The camera failed the capture"
                + (failure == null ? "" : ", reason " + failure.getReason()));
    }
}
