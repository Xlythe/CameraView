package com.xlythe.view.camera;

import android.graphics.Matrix;
import android.media.Image;
import android.util.Log;
import android.util.Size;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.camera.core.ExperimentalGetImage;
import androidx.camera.core.ImageProxy;

import com.google.mlkit.vision.common.InputImage;
import com.xlythe.view.camera.text.MlKitText;
import com.xlythe.view.camera.text.TextRecognizer;

import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CameraX ImageAnalysis adapter for {@link CameraView#enterTextRecognizer}, as
 * {@link CameraXBarcodeAnalyzer} is for barcodes. Each result is mapped onto the view.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class CameraXTextAnalyzer implements CameraXFrameAnalyzer {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();
    /** ML Kit's recogniser for the chosen script. */
    private final com.google.mlkit.vision.text.TextRecognizer mClient;
    /** Told what the camera can read. */
    private final CameraView.TextRecognitionListener mListener;
    /** Executor serializing listener and image completion callbacks: the main thread. */
    private final Executor mCallbackExecutor;
    /** The view the preview is shown in, whose size the results are mapped to. */
    private final CameraView mCameraView;
    /** Ensures no callbacks are delivered after the analyzer closes. */
    private final AtomicBoolean mClosed = new AtomicBoolean();
    /** Whether the bound lens is shown mirrored, so results are mirrored to match. */
    private volatile boolean mMirrored;

    /**
     * @throws RuntimeException if ML Kit cannot build the model's client on this device
     */
    public CameraXTextAnalyzer(@NonNull CameraView.TextRecognitionListener listener,
            @NonNull Executor callbackExecutor, @NonNull CameraView cameraView,
            @TextRecognizer.Script int script) {
        mListener = listener;
        mCallbackExecutor = callbackExecutor;
        mCameraView = cameraView;
        mClient = MlKitText.client(script);
    }

    @MainThread
    @Override public void setMirrored(boolean mirrored) {
        mMirrored = mirrored;
    }

    @ExperimentalGetImage
    @Override public void analyze(@NonNull ImageProxy imageProxy) {
        if (mClosed.get()) {
            imageProxy.close();
            return;
        }
        Image mediaImage = imageProxy.getImage();
        if (mediaImage == null) {
            imageProxy.close();
            return;
        }
        int rotation = imageProxy.getImageInfo().getRotationDegrees();
        int width = imageProxy.getWidth();
        int height = imageProxy.getHeight();
        Size upright = TransformMath.rotateSize(new Size(width, height), rotation);
        boolean mirrored = mMirrored;
        InputImage image = InputImage.fromMediaImage(mediaImage, rotation);
        try {
            mClient.process(image)
                    .addOnSuccessListener(mCallbackExecutor, text -> {
                        if (mClosed.get()) return;
                        // CameraX turns analysis frames for the display already, so the upright
                        // frame needs no further turn to match the preview.
                        Matrix toView = TextRecognizer.uprightToView(upright.getWidth(),
                                upright.getHeight(), 0, mirrored, mCameraView.getWidth(),
                                mCameraView.getHeight());
                        mListener.onTextRecognized(
                                MlKitText.map(text, rotation, width, height, toView));
                    })
                    .addOnFailureListener(mCallbackExecutor,
                            error -> Log.w(TAG, "CameraX text recognition failed", error))
                    .addOnCompleteListener(mCallbackExecutor, ignored -> imageProxy.close());
        } catch (RuntimeException error) {
            imageProxy.close();
            Log.w(TAG, "CameraX text recognition could not start", error);
        }
    }

    @Override public void close() {
        if (mClosed.compareAndSet(false, true)) mClient.close();
    }
}
