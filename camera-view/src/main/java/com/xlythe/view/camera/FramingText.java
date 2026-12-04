package com.xlythe.view.camera;

import android.graphics.Matrix;
import android.media.Image;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.xlythe.view.camera.text.MlKitText;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextRecognizer;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads the text in the frames framing analysis looks at, with ML Kit's text recognition.
 *
 * <p>Kept apart from {@link FramingAnalysis}, which runs without ML Kit, as
 * {@link FramingBarcodes} is, so that nothing loads ML Kit's classes until text is asked for and
 * a model is there.</p>
 */
@RequiresApi(21)
final class FramingText implements FramingAnalysis.TextReader {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.TAG;

    /** How long a read may take before it is logged as slow. It is waited for regardless. */
    private static final long SLOW_READ_MILLIS = 10_000;

    /** Reads the text. */
    private final com.google.mlkit.vision.text.TextRecognizer mClient;

    /** Ensures the model is closed exactly once. */
    private final AtomicBoolean mClosed = new AtomicBoolean();

    /**
     * @param script the model to read with, which the app includes
     * @throws RuntimeException or a {@link LinkageError} where ML Kit cannot build the model's
     *     client on this device, which the caller takes as no text
     */
    FramingText(@TextRecognizer.Script int script) {
        mClient = MlKitText.client(script);
    }

    @Override
    @WorkerThread
    @Nullable
    public RecognizedText read(@NonNull Image image, int rotationDegrees) {
        if (mClosed.get()) {
            return null;
        }
        return await(mClient.process(InputImage.fromMediaImage(image, rotationDegrees)),
                rotationDegrees, image.getWidth(), image.getHeight());
    }

    @Override
    @WorkerThread
    @Nullable
    public RecognizedText readNv21(@NonNull byte[] nv21, int width, int height,
            int rotationDegrees) {
        if (mClosed.get()) {
            return null;
        }
        InputImage image;
        try {
            image = InputImage.fromByteArray(nv21, width, height, rotationDegrees,
                    InputImage.IMAGE_FORMAT_NV21);
        } catch (IllegalArgumentException error) {
            Log.w(TAG, "A preview frame's text could not be read", error);
            return null;
        }
        return await(mClient.process(image), rotationDegrees, width, height);
    }

    /**
     * The text a read found, in the frame turned upright, waiting for it: the frame it reads
     * stays the caller's until it is done. Null where it failed.
     *
     * @param width the frame's width as the camera wrote it
     * @param height the frame's height as the camera wrote it
     */
    @WorkerThread
    @Nullable
    private RecognizedText await(@NonNull Task<Text> task, int rotationDegrees, int width,
            int height) {
        if (mClosed.get()) {
            return null;
        }
        Text text;
        try {
            text = MlKitTasks.awaitFrameRead(task, SLOW_READ_MILLIS, "Text recognition");
        } catch (ExecutionException | CancellationException error) {
            Log.w(TAG, "Text recognition failed", error);
            return null;
        }
        return MlKitText.map(text, rotationDegrees, width, height, new Matrix());
    }

    @Override
    @AnyThread
    public void close() {
        if (mClosed.compareAndSet(false, true)) {
            mClient.close();
        }
    }
}
