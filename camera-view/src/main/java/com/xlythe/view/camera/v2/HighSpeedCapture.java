package com.xlythe.view.camera.v2;

import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CaptureRequest;
import android.os.Handler;
import android.view.Surface;

import java.util.List;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

/**
 * The two camera calls a slow-motion recording needs and an ordinary one does not, both from API
 * 23, held here so that nothing below it loads them.
 */
@RequiresApi(23)
final class HighSpeedCapture {
    private HighSpeedCapture() {}

    /**
     * Asks the device for a constrained high-speed session.
     *
     * <p>A kind of session rather than a setting on one: it takes the preview and the recording
     * and nothing else, both at a size the camera published for high speed, which is why a
     * slow-motion recording has no still output.</p>
     */
    static void createSession(@NonNull CameraDevice device, @NonNull List<Surface> surfaces,
            @NonNull CameraCaptureSession.StateCallback callback, @NonNull Handler handler)
            throws CameraAccessException {
        device.createConstrainedHighSpeedCaptureSession(surfaces, callback, handler);
    }

    /**
     * Repeats a request in the batches the camera runs at high speed.
     *
     * <p>A camera at 240 frames a second takes its requests several at a time, and the batch is
     * the camera's to build: createHighSpeedRequestList expands the one request, and
     * setRepeatingRequest on this session throws rather than doing it.</p>
     */
    static void setRepeatingBurst(@NonNull CameraCaptureSession session,
            @NonNull CaptureRequest request,
            @Nullable CameraCaptureSession.CaptureCallback callback, @NonNull Handler handler)
            throws CameraAccessException {
        CameraConstrainedHighSpeedCaptureSession highSpeed =
                (CameraConstrainedHighSpeedCaptureSession) session;
        session.setRepeatingBurst(highSpeed.createHighSpeedRequestList(request), callback, handler);
    }
}
