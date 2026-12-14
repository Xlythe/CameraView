package com.xlythe.view.camera;

import android.view.TextureView;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;

import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;

/**
 * Hears a view's {@link CameraView.OnCameraStateChangedListener} in order, and shows frames in its
 * preview the way the platform does, for the tests of when the preview starts and when the camera
 * fails on each backend.
 */
public final class CameraStateRecorder implements CameraView.OnCameraStateChangedListener {
    /** What was heard, in order: "opened", "closed", "preview" and "error". */
    private final List<String> mEvents = new ArrayList<>();

    /** The errors heard, in order. */
    private final List<CameraError> mErrors = new ArrayList<>();

    @Override
    public void onCameraOpened() {
        mEvents.add("opened");
    }

    @Override
    public void onCameraClosed() {
        mEvents.add("closed");
    }

    @Override
    public void onPreviewStarted() {
        mEvents.add("preview");
    }

    @Override
    public void onCameraError(@NonNull CameraError error) {
        mEvents.add("error");
        mErrors.add(error);
    }

    /** Everything heard so far, in order. */
    @NonNull
    public List<String> events() {
        return new ArrayList<>(mEvents);
    }

    /** The errors heard so far, in order. */
    @NonNull
    public List<CameraError> errors() {
        return new ArrayList<>(mErrors);
    }

    /** How many times the preview was told to have started. */
    public int previewStarts() {
        int count = 0;
        for (String event : mEvents) {
            if (event.equals("preview")) count++;
        }
        return count;
    }

    /**
     * Shows a frame in the view's current preview, as a camera or renderer queueing one into its
     * texture does. Needs {@link ShadowAvailableTextureView}.
     */
    public static void showFrame(@NonNull CameraView view) {
        TextureView preview = ReflectionHelpers.getField(view, "mCameraView");
        ShadowAvailableTextureView shadow = Shadow.extract(preview);
        shadow.showFrame();
    }
}
