package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.ExecutionException;

/**
 * Segments the subject out of one picture with ML Kit's selfie segmenter, for background blur on
 * a picture the camera's frames could not be drawn for live.
 *
 * <p>Loaded only once {@link SegmentationAnalyzer#isAvailable()} says the app has ML Kit's
 * segmenter, since every reference here is to it.</p>
 */
@RequiresApi(21)
final class StillSegmenter {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** How long the model may take before the wait is logged as slow. */
    private static final long SLOW_MILLIS = 10_000;

    private StillSegmenter() {}

    /**
     * The subject's mask for an upright picture, the size of the picture, or null where the
     * model would not run.
     */
    @WorkerThread
    @Nullable
    static float[] segment(@NonNull Bitmap upright) {
        Segmenter segmenter;
        try {
            segmenter = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                    .build());
        } catch (RuntimeException | LinkageError error) {
            // As for the live segmenter: the model ships inside the app, so this is ML Kit
            // unable to build the client, not a device unable to segment.
            Log.w(TAG, SegmentationAnalyzer.UNAVAILABLE, error);
            return null;
        }
        try {
            Task<com.google.mlkit.vision.segmentation.SegmentationMask> task =
                    segmenter.process(InputImage.fromBitmap(upright, 0));
            com.google.mlkit.vision.segmentation.SegmentationMask mask =
                    MlKitTasks.awaitFrameRead(task, SLOW_MILLIS, "Segmenting a picture");
            if (mask.getWidth() != upright.getWidth() || mask.getHeight() != upright.getHeight()) {
                Log.w(TAG, "The segmenter's mask is not the picture's size");
                return null;
            }
            ByteBuffer buffer = mask.getBuffer();
            buffer.rewind();
            FloatBuffer floats = buffer.order(ByteOrder.nativeOrder()).asFloatBuffer();
            float[] confidence = new float[mask.getWidth() * mask.getHeight()];
            floats.get(confidence);
            return confidence;
        } catch (ExecutionException | RuntimeException error) {
            // A cancelled task, a CancellationException, is a RuntimeException too.
            Log.w(TAG, "Segmenting a picture failed", error);
            return null;
        } finally {
            segmenter.close();
        }
    }
}
