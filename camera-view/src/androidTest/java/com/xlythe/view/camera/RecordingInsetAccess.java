package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.gl.RecordingInset;

import java.lang.reflect.Field;

/** Reaches a CameraView's recording inset for the device tests, to measure what it costs. */
public final class RecordingInsetAccess {
    private RecordingInsetAccess() {}

    /** The inset the view draws, or null while none is set. Main thread only. */
    @Nullable
    public static RecordingInset inset(@NonNull CameraView view) {
        return view.getRecordingInset();
    }

    /**
     * Whether the view's camera can be used now. The old API reopens its camera for a renderer
     * set while its frames are not drawn through GL, and the view stays open meanwhile (#696).
     * Main thread only.
     */
    public static boolean isCameraReady(@NonNull CameraView view) {
        try {
            Field module = CameraView.class.getDeclaredField("mCameraModule");
            module.setAccessible(true);
            return ((ICameraModule) module.get(view)).isCameraReady();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("CameraView keeps its backend elsewhere now", e);
        }
    }
}
