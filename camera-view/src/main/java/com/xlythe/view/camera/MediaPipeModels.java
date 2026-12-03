package com.xlythe.view.camera;

import android.content.Context;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * What every MediaPipe feature of this library shares: whether MediaPipe is in the app at all,
 * and reading the model the app supplies, from its assets or a file it downloaded.
 *
 * <p>MediaPipe is an optional dependency, as ML Kit is on the core build, so nothing here names
 * one of its types: a class is looked for by name, and a model is read as bytes.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class MediaPipeModels {
    /** The lowest API MediaPipe's tasks support. */
    public static final int MIN_SDK = 24;

    /** The buffer a model is read through. */
    private static final int BUFFER_BYTES = 64 * 1024;

    private MediaPipeModels() {}

    /**
     * Whether a MediaPipe task can run here: the device is recent enough, and the app includes
     * the class. Checked by name and without initializing the class, which would load MediaPipe's
     * native library, so a missing dependency is a false rather than an error later.
     */
    public static boolean isAvailable(@NonNull String taskClass) {
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            return false;
        }
        try {
            Class.forName(taskClass, false, MediaPipeModels.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError error) {
            return false;
        }
    }

    /**
     * Reads a model whole.
     *
     * @param file the model, or null to read {@code asset}
     * @param asset the model's path in the app's assets, read when {@code file} is null
     * @throws IOException if there is no such model
     */
    @WorkerThread
    @NonNull
    public static byte[] read(@NonNull Context context, @Nullable File file,
            @NonNull String asset) throws IOException {
        try (InputStream input = file != null ? new FileInputStream(file)
                : context.getAssets().open(asset)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[BUFFER_BYTES];
            int read;
            while ((read = input.read(buffer)) != -1) {
                bytes.write(buffer, 0, read);
            }
            return bytes.toByteArray();
        }
    }

    /** A model's bytes in the direct buffer MediaPipe requires. */
    @NonNull
    public static ByteBuffer direct(@NonNull byte[] model) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(model.length).order(ByteOrder.nativeOrder());
        buffer.put(model).position(0);
        return buffer;
    }
}
