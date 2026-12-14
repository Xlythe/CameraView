package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.gl.RecordingInset;

/** Reaches a CameraView's recording inset for the device tests, to measure what it costs. */
public final class RecordingInsetAccess {
    private RecordingInsetAccess() {}

    /** The inset the view draws, or null while none is set. Main thread only. */
    @Nullable
    public static RecordingInset inset(@NonNull CameraView view) {
        return view.getRecordingInset();
    }
}
