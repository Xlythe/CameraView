package com.xlythe.view.camera;

import android.graphics.Rect;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.OisSample;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

/**
 * Hands a module the lens shifts a Camera2 capture result carries: how far optical
 * stabilisation moved the lens's optical centre at moments during the frame, where the camera
 * was asked for them and can say. The Camera2 and CameraX backends both read their results
 * through here.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@RequiresApi(28)
public final class LensShifts {
    private LensShifts() {}

    /**
     * Passes the result's lens shifts, if it has any, to the module, with the part of the
     * sensor the frame's picture was cut from. A result that does not say that part cannot be
     * mapped onto the video's pixels, so its shifts are left out.
     */
    @WorkerThread
    public static void report(@NonNull ICameraModule module, @NonNull CaptureResult result) {
        OisSample[] samples = result.get(CaptureResult.STATISTICS_OIS_SAMPLES);
        if (samples == null || samples.length == 0) {
            return;
        }
        Rect crop = result.get(CaptureResult.SCALER_CROP_REGION);
        if (crop == null || crop.width() <= 0 || crop.height() <= 0) {
            return;
        }
        // From Android 11 a zoom ratio narrows the crop further, about its centre.
        float zoom = 1;
        if (Build.VERSION.SDK_INT >= 30) {
            Float ratio = result.get(CaptureResult.CONTROL_ZOOM_RATIO);
            if (ratio != null && ratio > 0) {
                zoom = ratio;
            }
        }
        long[] timestamps = new long[samples.length];
        float[] x = new float[samples.length];
        float[] y = new float[samples.length];
        for (int i = 0; i < samples.length; i++) {
            timestamps[i] = samples[i].getTimestamp();
            x[i] = samples[i].getXshift();
            y[i] = samples[i].getYshift();
        }
        module.onLensShifts(timestamps, x, y, crop.width() / zoom, crop.height() / zoom);
    }
}
