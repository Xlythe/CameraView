package com.xlythe.view.camera.edit;

import android.content.Context;
import android.graphics.Bitmap;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.ByteBufferExtractor;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.NormalizedKeypoint;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenterResult;
import com.google.mediapipe.tasks.vision.interactivesegmenterlegacy.InteractiveSegmenterLegacy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.List;
import java.util.Optional;

/**
 * MediaPipe's interactive segmenter, behind {@link ObjectSelector.PointSource}: given a point, it
 * segments whatever object is there. The only class that names MediaPipe's segmenter types, so
 * an app without MediaPipe never loads it: {@link ObjectSelector#isInteractiveAvailable} is asked
 * first.
 *
 * <p>Google publishes the model on its own storage as {@code magic_touch.tflite}, which MediaPipe
 * drives through the segmenter it now calls legacy; the newer one reads strokes and takes a model
 * published elsewhere.</p>
 */
@RequiresApi(24)
final class MediaPipeInteractiveSegmenter implements ObjectSelector.PointSource {
    /** Loaded to learn whether MediaPipe's interactive segmenter is on the classpath. */
    static final String MEDIAPIPE_CLASS = "com.google.mediapipe.tasks.vision"
            + ".interactivesegmenterlegacy.InteractiveSegmenterLegacy";

    /**
     * One call into the segmenter. MediaPipe's loads its native library as its class loads, so a
     * test stands in for it here instead.
     */
    @VisibleForTesting
    interface Call {
        @NonNull
        ImageSegmenterResult segment(@NonNull MPImage image, float x, float y);

        void close();
    }

    /** The segmenter, released by {@link #close}. */
    private final Call mCall;

    @VisibleForTesting
    MediaPipeInteractiveSegmenter(@NonNull Call call) {
        mCall = call;
    }

    /**
     * Builds the segmenter from a model, asking for the object's confidence rather than a hard
     * mask, so a selection's edge is as soft as the model's.
     *
     * @param model the {@code .tflite} model, in a direct buffer as MediaPipe requires
     * @throws RuntimeException if MediaPipe refuses the model
     */
    @NonNull
    static MediaPipeInteractiveSegmenter create(@NonNull Context context,
            @NonNull ByteBuffer model) {
        InteractiveSegmenterLegacy segmenter = InteractiveSegmenterLegacy.createFromOptions(
                context, InteractiveSegmenterLegacy.InteractiveSegmenterLegacyOptions.builder()
                        .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(model).build())
                        .setOutputConfidenceMasks(true)
                        .setOutputCategoryMask(false)
                        .build());
        return new MediaPipeInteractiveSegmenter(new Call() {
            @NonNull
            @Override
            public ImageSegmenterResult segment(@NonNull MPImage image, float x, float y) {
                return segmenter.segment(image, InteractiveSegmenterLegacy.RegionOfInterest
                        .create(NormalizedKeypoint.create(x, y)));
            }

            @Override
            public void close() {
                segmenter.close();
            }
        });
    }

    @WorkerThread
    @NonNull
    @Override
    public ObjectSelector.Grid segmentAt(@NonNull Bitmap picture, float x, float y)
            throws IOException {
        // Left open: closing it recycles the bitmap, which stays the selector's.
        MPImage image = new BitmapImageBuilder(picture).build();
        return toGrid(mCall.segment(image, x, y));
    }

    @Override
    public void close() {
        mCall.close();
    }

    /**
     * The object's confidence as a grid. The model's one mask is the object; a model that also
     * reports the background puts the object last.
     *
     * @throws IOException if the model gave no mask
     */
    @VisibleForTesting
    @NonNull
    static ObjectSelector.Grid toGrid(@NonNull ImageSegmenterResult result) throws IOException {
        Optional<List<MPImage>> masks = result.confidenceMasks();
        if (!masks.isPresent() || masks.get().isEmpty()) {
            throw new IOException("The interactive segmenter gave no mask");
        }
        MPImage mask = masks.get().get(masks.get().size() - 1);
        int width = mask.getWidth();
        int height = mask.getHeight();
        FloatBuffer values = ByteBufferExtractor.extract(mask).duplicate()
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        if (values.remaining() < width * height) {
            throw new IOException("The interactive segmenter's mask is short");
        }
        float[] confidence = new float[width * height];
        values.get(confidence);
        return new ObjectSelector.Grid(confidence, width, height);
    }
}
