package com.xlythe.view.camera;

import android.content.Context;
import android.graphics.Bitmap;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer;
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizerResult;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * MediaPipe's gesture recognizer, behind {@link PalmDetector.Recognizer}. The only class that
 * names MediaPipe's gesture types, so an app without MediaPipe never loads it:
 * {@link PalmDetector#isAvailable} is asked first.
 */
@RequiresApi(24)
final class MediaPipeGestures implements PalmDetector.Recognizer {
    /** Loaded to learn whether MediaPipe's gesture recognizer is on the classpath. */
    static final String MEDIAPIPE_CLASS =
            "com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer";

    /** The gesture model's name for an open hand, palm towards the camera. */
    @VisibleForTesting
    static final String OPEN_PALM = "Open_Palm";

    /**
     * How sure the model has to be. Its other answers for a raised hand, "None" among them,
     * share what is left, so an open palm it is unsure of is usually something else.
     */
    @VisibleForTesting
    static final float MIN_SCORE = 0.6f;

    /** Hands looked at in a frame: the person taking the picture and one more. */
    private static final int MAX_HANDS = 2;

    /**
     * One call into the recognizer. MediaPipe's loads its native library as its class loads, so
     * a test stands in for it here instead.
     */
    @VisibleForTesting
    interface Call {
        @NonNull
        GestureRecognizerResult recognize(@NonNull MPImage image, long timestampMillis);

        void close();
    }

    /** The recognizer, released by {@link #close}. */
    private final Call mCall;

    @VisibleForTesting
    MediaPipeGestures(@NonNull Call call) {
        mCall = call;
    }

    /**
     * Builds the recognizer from a model, in video mode, which follows a hand from frame to frame
     * instead of looking for it afresh in each.
     *
     * @param model the {@code .task} bundle, in a direct buffer as MediaPipe requires
     * @throws RuntimeException if MediaPipe refuses the model
     */
    @NonNull
    static MediaPipeGestures create(@NonNull Context context, @NonNull ByteBuffer model) {
        GestureRecognizer recognizer = GestureRecognizer.createFromOptions(context,
                GestureRecognizer.GestureRecognizerOptions.builder()
                        .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(model).build())
                        .setRunningMode(RunningMode.VIDEO)
                        .setNumHands(MAX_HANDS)
                        .build());
        return new MediaPipeGestures(new Call() {
            @NonNull
            @Override
            public GestureRecognizerResult recognize(@NonNull MPImage image,
                    long timestampMillis) {
                return recognizer.recognizeForVideo(image, timestampMillis);
            }

            @Override
            public void close() {
                recognizer.close();
            }
        });
    }

    @WorkerThread
    @Override
    public boolean hasOpenPalm(@NonNull Bitmap upright, long timestampMillis) {
        // Left open: closing it recycles the bitmap, which stays the caller's.
        MPImage image = new BitmapImageBuilder(upright).build();
        return hasOpenPalm(mCall.recognize(image, timestampMillis));
    }

    @Override
    public void close() {
        mCall.close();
    }

    /** Whether any hand's likeliest gesture is an open palm the model is sure of. */
    @VisibleForTesting
    static boolean hasOpenPalm(@NonNull GestureRecognizerResult result) {
        for (List<Category> hand : result.gestures()) {
            if (hand.isEmpty()) {
                continue;
            }
            Category likeliest = hand.get(0);
            for (Category category : hand) {
                if (category.score() > likeliest.score()) {
                    likeliest = category;
                }
            }
            if (OPEN_PALM.equals(likeliest.categoryName()) && likeliest.score() >= MIN_SCORE) {
                return true;
            }
        }
        return false;
    }
}
