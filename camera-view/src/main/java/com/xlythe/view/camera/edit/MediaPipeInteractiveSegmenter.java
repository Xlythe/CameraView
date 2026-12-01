package com.xlythe.view.camera.edit;

import android.content.Context;
import android.graphics.Bitmap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.ByteBufferExtractor;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.NormalizedKeypoint;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.interactivesegmenter.InteractiveSegmenter;
import com.google.mediapipe.tasks.vision.interactivesegmenter.InteractiveSegmenterOptions;
import com.google.mediapipe.tasks.vision.interactivesegmenter.Stroke;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;

/**
 * MediaPipe's interactive segmenter, behind {@link ObjectSelector.PointSource}: given a point, it
 * segments whatever object is there. The only class that names MediaPipe's segmenter types, so
 * an app without MediaPipe never loads it: {@link ObjectSelector#isInteractiveAvailable} is asked
 * first.
 *
 * <p>The segmenter reads a picture once, with {@code setImage}, and then segments it for each
 * point, so a picture is handed over only when it changes. Its model is Google's
 * {@code interactive_segmentation.task}.</p>
 */
@RequiresApi(24)
final class MediaPipeInteractiveSegmenter implements ObjectSelector.PointSource {
    /** Loaded to learn whether MediaPipe's interactive segmenter is on the classpath. */
    static final String MEDIAPIPE_CLASS =
            "com.google.mediapipe.tasks.vision.interactivesegmenter.InteractiveSegmenter";

    /**
     * The calls into the segmenter. MediaPipe's loads its native library as its class loads, so a
     * test stands in for it here instead.
     */
    @VisibleForTesting
    interface Call {
        void setImage(@NonNull MPImage image);

        /** The mask of the object at a point, as fractions of the picture set. */
        @NonNull
        MPImage segment(float x, float y);

        void close();
    }

    /** The segmenter, released by {@link #close}. */
    private final Call mCall;
    /** The picture the segmenter last read, so the same one is not read again. */
    @Nullable
    private Bitmap mPicture;

    @VisibleForTesting
    MediaPipeInteractiveSegmenter(@NonNull Call call) {
        mCall = call;
    }

    /**
     * Builds the segmenter from a model file, which MediaPipe maps through its descriptor. Its
     * native side reads a model handed over in memory as missing, so a file goes this way.
     *
     * @throws RuntimeException if MediaPipe refuses the model
     */
    @NonNull
    static MediaPipeInteractiveSegmenter create(@NonNull Context context, int descriptor) {
        return create(context, BaseOptions.builder().setModelAssetFileDescriptor(descriptor)
                .build());
    }

    /**
     * Builds the segmenter from a model in the app's assets, which MediaPipe reads itself.
     *
     * @throws RuntimeException if MediaPipe refuses the model or there is none
     */
    @NonNull
    static MediaPipeInteractiveSegmenter createFromAsset(@NonNull Context context,
            @NonNull String asset) {
        return create(context, BaseOptions.builder().setModelAssetPath(asset).build());
    }

    @NonNull
    private static MediaPipeInteractiveSegmenter create(@NonNull Context context,
            @NonNull BaseOptions options) {
        InteractiveSegmenter segmenter = InteractiveSegmenter.createFromOptions(context,
                InteractiveSegmenterOptions.builder().setBaseOptions(options).build());
        return new MediaPipeInteractiveSegmenter(new Call() {
            @Override
            public void setImage(@NonNull MPImage image) {
                segmenter.setImage(image);
            }

            @NonNull
            @Override
            public MPImage segment(float x, float y) {
                // A tap is a stroke of one point, marking what to keep.
                return segmenter.segment(Collections.singletonList(Stroke.builder()
                        .setBrushMode(Stroke.BrushMode.POSITIVE)
                        .setPoints(Collections.singletonList(NormalizedKeypoint.create(x, y)))
                        .setCompleted(true)
                        .build()));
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
    public synchronized ObjectSelector.Grid segmentAt(@NonNull Bitmap picture, float x, float y)
            throws IOException {
        if (picture != mPicture) {
            // Left open: closing it recycles the bitmap, which stays the selector's.
            mCall.setImage(new BitmapImageBuilder(picture).build());
            mPicture = picture;
        }
        return toGrid(mCall.segment(x, y));
    }

    @Override
    public synchronized void close() {
        mPicture = null;
        mCall.close();
    }

    /**
     * The object's mask as a grid of confidences: from floats as they are, or from bytes as
     * fractions of 255, whichever the model gives.
     *
     * @throws IOException if the mask is neither
     */
    @VisibleForTesting
    @NonNull
    static ObjectSelector.Grid toGrid(@NonNull MPImage mask) throws IOException {
        int width = mask.getWidth();
        int height = mask.getHeight();
        int cells = width * height;
        ByteBuffer bytes = ByteBufferExtractor.extract(mask).duplicate();
        bytes.position(0);
        float[] confidence = new float[cells];
        if (cells > 0 && bytes.remaining() == cells * 4) {
            bytes.order(ByteOrder.nativeOrder()).asFloatBuffer().get(confidence);
        } else if (cells > 0 && bytes.remaining() == cells) {
            for (int i = 0; i < cells; i++) {
                confidence[i] = (bytes.get(i) & 0xFF) / 255f;
            }
        } else {
            throw new IOException("The interactive segmenter's mask is " + bytes.remaining()
                    + " bytes for " + width + "x" + height);
        }
        return new ObjectSelector.Grid(confidence, width, height);
    }
}
