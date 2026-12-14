package com.xlythe.view.camera;

import android.Manifest;
import android.graphics.Matrix;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.annotation.UiThread;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.stream.VideoRecorder;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextRecognizer;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Recognises the text the camera can see, as {@link BarcodeScanner} scans its barcodes, for a
 * backend without an analysis use case of its own. Frames come from a {@link FrameStream} where
 * the backend can fill one, and otherwise from the preview frames the original camera API hands
 * over, as a sweep reads them. Each result is mapped onto the view and handed over on the main
 * thread.
 */
@RequiresApi(21)
final class TextScanner {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** How long recognition may take before it is logged as slow. It is waited for regardless. */
    private static final long SLOW_RECOGNITION_MILLIS = 10_000;

    /** The view the frames are previewed on, which results are mapped onto. */
    @NonNull private final CameraView mCameraView;
    /**
     * The model, built off the main thread, which starts this. Its reader reads frames turned so
     * that the model boxes their text where it is.
     */
    private final TextClient mClient;
    /** Told what the camera can read. */
    private final CameraView.TextRecognitionListener mListener;
    /** Where the listener is called. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    /** Ensures the model is closed once, and nothing is reported after it is. */
    private final AtomicBoolean mStopped = new AtomicBoolean();
    /** The stream frames are read from, or null when they come from preview frames. */
    @Nullable private FrameStream mFrames;
    /** The backend handing over preview frames, or null when they come from a stream. */
    @Nullable private ICameraModule mPreviewFrameSource;
    /** Whether a preview frame is being read, so the ones arriving meanwhile are dropped. */
    private boolean mReadingPreviewFrame;

    /**
     * @throws RuntimeException where ML Kit was never initialised. The model's client is built
     *     off the caller's thread, and a client that cannot be built reads no frames.
     */
    TextScanner(@NonNull CameraView cameraView,
            @NonNull CameraView.TextRecognitionListener listener,
            @TextRecognizer.Script int script) {
        mClient = new TextClient(script);
        mCameraView = cameraView;
        mListener = listener;
    }

    /** Starts reading the frames of a backend that fills a stream. */
    @RequiresPermission(Manifest.permission.CAMERA)
    void startFrames(@NonNull VideoRecorder.Canvas canvas) {
        FrameStream frames =
                new FrameStream(canvas, mCameraView, new FrameStream.Params(), this::processFrame);
        mFrames = frames;
        frames.start();
    }

    /**
     * Starts reading the preview frames of a backend that hands them over.
     *
     * @return whether the backend will hand them over
     */
    @UiThread
    boolean startPreviewFrames(@NonNull ICameraModule module) {
        if (!module.setPreviewFrameListener(this::processPreviewFrame)) {
            return false;
        }
        mPreviewFrameSource = module;
        return true;
    }

    /** Stops reading frames and releases the model. */
    @UiThread
    void stop() {
        if (mFrames != null) {
            mFrames.close();
        }
        if (mPreviewFrameSource != null) {
            mPreviewFrameSource.setPreviewFrameListener(null);
        }
        if (mStopped.compareAndSet(false, true)) {
            mClient.close();
        }
    }

    @WorkerThread
    private void processFrame(@NonNull FrameStream.Frame frame) {
        if (mStopped.get()) {
            return;
        }
        // Only the first frame waits, while the client is built.
        TextReader reader = mClient.awaitReader();
        if (reader == null) {
            return;
        }
        TextReader.Read read;
        try {
            read = MlKitTasks.awaitFrameRead(
                    reader.read(frame.getImage(), frame.getRotationDegrees()),
                    SLOW_RECOGNITION_MILLIS, "Text recognition");
        } catch (ExecutionException | CancellationException e) {
            Log.w(TAG, "Text recognition failed", e);
            return;
        }
        boolean mirrored = frame.isMirrored();
        // Mapped on the main thread, where the view's size and the display's turn are read.
        mMainHandler.post(() -> deliver(read, mirrored));
    }

    /**
     * Reads one preview frame, unless one is being read already. The frame's bytes are read after
     * the callback returns, and given back to the camera once the read is done.
     */
    @UiThread
    private void processPreviewFrame(@NonNull byte[] nv21, int width, int height,
            int rotationDegrees, boolean frontFacing, @NonNull Runnable release) {
        if (mStopped.get() || mReadingPreviewFrame) {
            release.run();
            return;
        }
        TextReader reader = mClient.reader();
        if (reader == null) {
            // The client is still being built, or could not be: the frames meanwhile go unread,
            // as do those that arrive while one is read.
            release.run();
            return;
        }
        mReadingPreviewFrame = true;
        try {
            reader.read(nv21, width, height, rotationDegrees)
                    .addOnSuccessListener(mMainHandler::post, read -> deliver(read, frontFacing))
                    .addOnFailureListener(mMainHandler::post,
                            error -> Log.w(TAG, "Text recognition failed", error))
                    .addOnCompleteListener(mMainHandler::post, ignored -> {
                        mReadingPreviewFrame = false;
                        release.run();
                    });
        } catch (RuntimeException error) {
            mReadingPreviewFrame = false;
            release.run();
            Log.w(TAG, "Text recognition could not start", error);
        }
    }

    /**
     * Maps what the model read onto the view and hands it over. The model reads the frame stood
     * upright for the device's natural orientation and then turned as its text needed, which
     * the preview turns back and once more for the display's.
     */
    @UiThread
    private void deliver(@NonNull TextReader.Read read, boolean mirrored) {
        if (mStopped.get()) {
            return;
        }
        Matrix toView = TextRecognizer.uprightToView(read.width, read.height,
                mCameraView.getDisplayRotation() + read.turn, mirrored, mCameraView.getWidth(),
                mCameraView.getHeight());
        mListener.onTextRecognized(MlKitText.map(read.text, toView));
    }
}
