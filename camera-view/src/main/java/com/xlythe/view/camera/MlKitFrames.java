package com.xlythe.view.camera;

import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import com.google.mlkit.vision.common.InputImage;

/**
 * ML Kit's images of a frame stream's frames: the camera's own {@code Image} where the frame has
 * one, and its planes copied into NV21 where it doesn't, as the old camera API's frames below API
 * 23 don't.
 */
@RequiresApi(19)
final class MlKitFrames {
    private MlKitFrames() {}

    /** The frame as ML Kit reads it, turned by the frame's own rotation. */
    @WorkerThread
    @NonNull
    static InputImage inputImage(@NonNull FrameStream.Frame frame) {
        if (frame.hasImage() && Build.VERSION.SDK_INT >= 19) {
            return InputImage.fromMediaImage(frame.getImage(), frame.getRotationDegrees());
        }
        return InputImage.fromByteArray(UprightFrames.toNv21(frame, 0), frame.getWidth(),
                frame.getHeight(), frame.getRotationDegrees(), InputImage.IMAGE_FORMAT_NV21);
    }
}
