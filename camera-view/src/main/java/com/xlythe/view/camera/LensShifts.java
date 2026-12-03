package com.xlythe.view.camera;

import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.OisSample;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;

/**
 * Hands a module the lens shifts a Camera2 capture result carries: how far optical
 * stabilisation moved the picture at moments during the frame, where the camera was asked for
 * them and can say. The Camera2 and CameraX backends both read their results through here.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@RequiresApi(28)
public final class LensShifts {
    private LensShifts() {}

    /** Passes the result's lens shifts, if it has any, to the module. */
    @AnyThread
    public static void report(@NonNull ICameraModule module, @NonNull CaptureResult result) {
        OisSample[] samples = result.get(CaptureResult.STATISTICS_OIS_SAMPLES);
        if (samples == null || samples.length == 0) {
            return;
        }
        long[] timestamps = new long[samples.length];
        float[] x = new float[samples.length];
        float[] y = new float[samples.length];
        for (int i = 0; i < samples.length; i++) {
            timestamps[i] = samples[i].getTimestamp();
            x[i] = samples[i].getXshift();
            y[i] = samples[i].getYshift();
        }
        module.onLensShifts(timestamps, x, y);
    }
}
