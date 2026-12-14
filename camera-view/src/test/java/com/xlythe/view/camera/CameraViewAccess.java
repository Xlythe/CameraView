package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.gl.RecordingInset;

import org.robolectric.util.ReflectionHelpers;

/** Reaches a CameraView's internals for tests in other packages. */
public final class CameraViewAccess {
    private CameraViewAccess() {}

    /** The recording inset the view draws, or null while none is set. */
    @Nullable
    public static RecordingInset getRecordingInset(@NonNull CameraView view) {
        return view.getRecordingInset();
    }

    /** The backend the view is using. */
    @NonNull
    public static ICameraModule getCameraModule(@NonNull CameraView view) {
        return ReflectionHelpers.getField(view, "mCameraModule");
    }
}
