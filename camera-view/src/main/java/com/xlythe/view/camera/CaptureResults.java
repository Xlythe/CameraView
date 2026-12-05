package com.xlythe.view.camera;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.xlythe.view.camera.ICameraModule.TAG;

/**
 * Builds the {@link CaptureResult} a listener is given. A success carries the capture's metadata,
 * which is read from the file, so it is read on a thread of its own and the result is delivered
 * on the main thread afterwards.
 */
final class CaptureResults {
    /** One daemon thread for every read, which is a few kilobytes of a file just written. */
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "CaptureResults");
        thread.setDaemon(true);
        return thread;
    });

    private CaptureResults() {}

    /**
     * Reads the metadata of a capture that worked, then hands {@code listener} its success on the
     * main thread.
     *
     * @param uris every file the capture wrote, the one it is reported as first
     * @param file the file it was written to, or null for one filed in the gallery
     */
    @AnyThread
    static void succeed(@NonNull Context context, @NonNull List<Uri> uris, @Nullable File file,
            @NonNull CameraView.OnCaptureResultListener listener) {
        Context applicationContext = context.getApplicationContext();
        Handler mainHandler = new Handler(Looper.getMainLooper());
        EXECUTOR.execute(() -> {
            MediaTags metadata = readMetadata(applicationContext, uris.get(0), file);
            mainHandler.post(() -> listener.onCaptureResult(
                    new CaptureResult.Success(uris, file, metadata)));
        });
    }

    /**
     * Runs an action on the main thread once every result {@link #succeed} has been given so far
     * has reached its listener: each is read on one thread, in turn, and posted from there.
     */
    static void afterReported(@NonNull Runnable action) {
        Handler mainHandler = new Handler(Looper.getMainLooper());
        EXECUTOR.execute(() -> mainHandler.post(action));
    }

    /** The capture's metadata, or null if it cannot be read back. */
    @WorkerThread
    @Nullable
    static MediaTags readMetadata(@NonNull Context context, @NonNull Uri uri,
            @Nullable File file) {
        try {
            return file != null ? MediaTags.open(file) : MediaTags.open(context, uri);
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Could not read back the metadata of " + uri, error);
            return null;
        }
    }
}
