package com.xlythe.view.camera;

import android.media.Image;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import com.google.android.gms.tasks.Task;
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

    /**
     * The model, built off the main thread, which makes this, and closed by {@link #close}. Its
     * reader reads frames turned so that the model boxes their text right.
     */
    private final TextClient mClient;

    /** Ensures the model is closed exactly once. */
    private final AtomicBoolean mClosed = new AtomicBoolean();

    /**
     * @param script the model to read with, which the app includes
     * @throws RuntimeException or a {@link LinkageError} where ML Kit was never initialised,
     *     which the caller takes as no text. The model's client is built off the caller's
     *     thread, and a client that cannot be built reads nothing.
     */
    FramingText(@TextRecognizer.Script int script) {
        mClient = new TextClient(script);
    }

    @Override
    @WorkerThread
    @Nullable
    public RecognizedText read(@NonNull Image image, int rotationDegrees) {
        TextReader reader = reader();
        if (reader == null) {
            return null;
        }
        return await(reader.read(image, rotationDegrees));
    }

    @Override
    @WorkerThread
    @Nullable
    public RecognizedText readNv21(@NonNull byte[] nv21, int width, int height,
            int rotationDegrees) {
        TextReader reader = reader();
        if (reader == null) {
            return null;
        }
        Task<TextReader.Read> task;
        try {
            task = reader.read(nv21, width, height, rotationDegrees);
        } catch (RuntimeException error) {
            Log.w(TAG, "A preview frame's text could not be read", error);
            return null;
        }
        return await(task);
    }

    /**
     * The reader, waiting for the client while it is built, which only the first frame does.
     * Null once closed, or where the client could not be built.
     */
    @WorkerThread
    @Nullable
    private TextReader reader() {
        if (mClosed.get()) {
            return null;
        }
        return mClient.awaitReader();
    }

    /**
     * The text a read found, in the frame turned upright, waiting for it: the frame it reads
     * stays the caller's until it is done. Null where it failed.
     */
    @WorkerThread
    @Nullable
    private RecognizedText await(@NonNull Task<TextReader.Read> task) {
        if (mClosed.get()) {
            return null;
        }
        TextReader.Read read;
        try {
            read = MlKitTasks.awaitFrameRead(task, SLOW_READ_MILLIS, "Text recognition");
        } catch (ExecutionException | CancellationException error) {
            Log.w(TAG, "Text recognition failed", error);
            return null;
        }
        // The reader may have turned the upright frame further for its text, so that turn is
        // undone: the frame upright fills its own size exactly.
        boolean sideways = read.turn % 180 != 0;
        int uprightWidth = sideways ? read.height : read.width;
        int uprightHeight = sideways ? read.width : read.height;
        return MlKitText.map(read.text, TextRecognizer.uprightToView(read.width, read.height,
                read.turn, false /* mirrored */, uprightWidth, uprightHeight));
    }

    @Override
    @AnyThread
    public void close() {
        if (mClosed.compareAndSet(false, true)) {
            mClient.close();
        }
    }
}
