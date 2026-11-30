package com.xlythe.view.camera;

import android.Manifest;
import android.graphics.Matrix;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.annotation.WorkerThread;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.xlythe.view.camera.stream.VideoRecorder;
import com.xlythe.view.camera.text.MlKitText;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextRecognizer;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Recognises the text the camera can see, as {@link BarcodeScanner} scans its barcodes: an ML
 * Kit analyzer on top of a {@link FrameStream}, for a backend whose frames are read that way.
 * Each result is mapped onto the view and handed over on the main thread.
 */
@RequiresApi(21)
final class TextScanner {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** How long recognition may take before it is logged as slow. It is waited for regardless. */
    private static final long SLOW_RECOGNITION_MILLIS = 10_000;

    /** The camera's frames. */
    private final FrameStream mFrames;
    /** The view the frames are previewed on, which results are mapped onto. */
    @NonNull private final CameraView mCameraView;
    /** The model. */
    private final com.google.mlkit.vision.text.TextRecognizer mClient;
    /** Told what the camera can read. */
    private final CameraView.TextRecognitionListener mListener;
    /** Where the listener is called. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    /** Ensures the model is closed once, and nothing is reported after it is. */
    private final AtomicBoolean mStopped = new AtomicBoolean();

    TextScanner(@NonNull VideoRecorder.Canvas canvas, @NonNull CameraView cameraView,
            @NonNull CameraView.TextRecognitionListener listener,
            @TextRecognizer.Script int script) {
        mClient = MlKitText.client(script);
        mCameraView = cameraView;
        mListener = listener;
        mFrames = new FrameStream(canvas, cameraView, new FrameStream.Params(), this::processFrame);
    }

    /** Starts reading frames. */
    @RequiresPermission(Manifest.permission.CAMERA)
    void start() {
        if (mStopped.get()) {
            Log.w(TAG, "A text scanner cannot be restarted");
            return;
        }
        mFrames.start();
    }

    /** Stops reading frames and releases the model. */
    void stop() {
        mFrames.close();
        if (mStopped.compareAndSet(false, true)) {
            mClient.close();
        }
    }

    @WorkerThread
    private void processFrame(@NonNull FrameStream.Frame frame) {
        if (mStopped.get()) {
            return;
        }
        InputImage image = InputImage.fromMediaImage(frame.getImage(), frame.getRotationDegrees());
        Text text;
        try {
            text = MlKitTasks.awaitFrameRead(mClient.process(image), SLOW_RECOGNITION_MILLIS,
                    "Text recognition");
        } catch (ExecutionException | CancellationException e) {
            Log.w(TAG, "Text recognition failed", e);
            return;
        }
        // The model reads the frame stood upright for the device's natural orientation, which the
        // preview turns once more for the display's.
        Size upright = frame.getUprightSize();
        Matrix toView = TextRecognizer.uprightToView(upright.getWidth(), upright.getHeight(),
                mCameraView.getDisplayRotation(), frame.isMirrored(), mCameraView.getWidth(),
                mCameraView.getHeight());
        RecognizedText recognized = MlKitText.map(text, toView);
        mMainHandler.post(() -> {
            if (!mStopped.get()) {
                mListener.onTextRecognized(recognized);
            }
        });
    }
}
