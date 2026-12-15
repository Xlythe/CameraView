package com.xlythe.view.camera;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PointF;
import android.graphics.Rect;
import android.os.Build;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer;
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizerResult;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.Face;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetector;
import com.google.mlkit.vision.face.FaceDetectorOptions;
import com.google.mlkit.vision.face.FaceLandmark;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.SegmentationMask;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;

/**
 * The detectors camera-view's own portrait features run, for camera-compose's face, hand and
 * person detectors on Android: ML Kit's face detection, as {@link SmileDetector} runs it;
 * MediaPipe's gesture recognizer, as {@link PalmDetector} runs it, for its hands' landmarks; and
 * ML Kit's selfie segmenter, as background replacement runs it. Each reads an upright picture,
 * which camera-compose has already turned as the scene reads, and gives points as fractions of
 * it.
 *
 * <p>Each is as optional here as it is for camera-view's features, and the methods named
 * {@code has...} say whether the app has it.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
@RequiresApi(21)
public final class PortraitReaders {
    private static final String TAG = CameraView.class.getSimpleName();

    /** How long a read may take before it is logged as slow. It is waited for regardless. */
    private static final long SLOW_READ_MILLIS = 10_000;

    /** What {@link #handAvailability} says. */
    @IntDef({HANDS_READY, HANDS_UNSUPPORTED, HANDS_MISSING})
    @Retention(RetentionPolicy.SOURCE)
    public @interface HandAvailability {}

    /** The app has MediaPipe and its model, and the device runs them. */
    public static final int HANDS_READY = 0;

    /** The device is older than MediaPipe's tasks support. */
    public static final int HANDS_UNSUPPORTED = 1;

    /** The app hasn't added MediaPipe's vision tasks, or its model. */
    public static final int HANDS_MISSING = 2;

    private PortraitReaders() {}

    /** Whether the app has ML Kit's face detection. */
    @AnyThread
    public static boolean hasFaceDetector() {
        return SmileDetector.isAvailable();
    }

    /** Whether the app has ML Kit's selfie segmenter. */
    @AnyThread
    public static boolean hasSegmenter() {
        return SegmentationAnalyzer.isAvailable();
    }

    /**
     * Whether hands can be found: MediaPipe's vision tasks are in the app, its gesture model is
     * in the app's assets under {@link PalmDetector#DEFAULT_MODEL_ASSET}, and the device runs
     * them.
     */
    @HandAvailability
    @AnyThread
    public static int handAvailability(@NonNull Context context) {
        if (Build.VERSION.SDK_INT < MediaPipeModels.MIN_SDK) {
            return HANDS_UNSUPPORTED;
        }
        if (!PalmDetector.isAvailable()) {
            return HANDS_MISSING;
        }
        try (InputStream ignored = context.getAssets().open(PalmDetector.DEFAULT_MODEL_ASSET)) {
            return HANDS_READY;
        } catch (IOException e) {
            return HANDS_MISSING;
        }
    }

    /** ML Kit's face detector, with the landmarks of each face. Reads one picture at a time. */
    public static final class Faces implements Closeable {
        /**
         * The smallest face found, as a fraction of the picture's width: a face at the back of
         * a group, where a smile shutter's is a face that matters.
         */
        private static final float MIN_FACE_SIZE = 0.05f;

        /**
         * ML Kit's landmarks, in the order camera-compose's FaceLandmark lists them: the person's
         * left eye, right eye, nose, and the left and right corners of their mouth. ML Kit names
         * sides as a selfie shows them, mirrored, so in a picture as the camera sees it, its left
         * eye is the person's right.
         */
        private static final int[] LANDMARKS = {
                FaceLandmark.RIGHT_EYE, FaceLandmark.LEFT_EYE, FaceLandmark.NOSE_BASE,
                FaceLandmark.MOUTH_RIGHT, FaceLandmark.MOUTH_LEFT,
        };

        /** The detector. */
        @NonNull
        private final FaceDetector mDetector;

        /** A detector. Check {@link #hasFaceDetector()} first. */
        @AnyThread
        public Faces() {
            mDetector = FaceDetection.getClient(new FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                    .setMinFaceSize(MIN_FACE_SIZE)
                    .build());
        }

        /**
         * The faces in an upright picture: each its bounds, left, top, right and bottom, then
         * five landmarks, x then y, the person's left eye, right eye, nose, the left and right
         * corners of their mouth; all fractions of the picture. A face ML Kit doesn't give all
         * five for is left out. None where ML Kit fails, as camera-view's own detector drops such
         * a frame.
         */
        @WorkerThread
        @NonNull
        public List<float[]> detect(@NonNull Bitmap upright) {
            List<Face> faces;
            try {
                faces = MlKitTasks.awaitFrameRead(mDetector.process(
                        InputImage.fromBitmap(upright, 0)), SLOW_READ_MILLIS, "Face detection");
            } catch (ExecutionException | CancellationException e) {
                Log.w(TAG, "Face detection failed", e);
                return Collections.emptyList();
            }
            float width = upright.getWidth();
            float height = upright.getHeight();
            List<float[]> found = new ArrayList<>(faces.size());
            for (Face face : faces) {
                float[] values = new float[4 + LANDMARKS.length * 2];
                Rect bounds = face.getBoundingBox();
                values[0] = bounds.left / width;
                values[1] = bounds.top / height;
                values[2] = bounds.right / width;
                values[3] = bounds.bottom / height;
                boolean complete = true;
                for (int i = 0; i < LANDMARKS.length; i++) {
                    FaceLandmark landmark = face.getLandmark(LANDMARKS[i]);
                    if (landmark == null) {
                        complete = false;
                        break;
                    }
                    PointF point = landmark.getPosition();
                    values[4 + i * 2] = point.x / width;
                    values[5 + i * 2] = point.y / height;
                }
                if (complete) {
                    found.add(values);
                }
            }
            return found;
        }

        @Override
        public void close() {
            mDetector.close();
        }
    }

    /**
     * MediaPipe's gesture recognizer, for its hands' landmarks, with {@link PalmDetector}'s
     * model. Reads one picture at a time.
     */
    @RequiresApi(24)
    public static final class Hands implements Closeable {
        /** MediaPipe's name of a left hand. */
        private static final String LEFT = "Left";

        /** The landmarks of a hand. */
        private static final int JOINTS = 21;

        /** The recognizer. */
        @NonNull
        private final GestureRecognizer mRecognizer;

        /**
         * A recognizer of up to {@code maxHands} hands. Check {@link #handAvailability} first.
         *
         * @throws IOException if the model can't be read
         */
        @WorkerThread
        public Hands(@NonNull Context context, int maxHands) throws IOException {
            ByteBuffer model = MediaPipeModels.direct(
                    MediaPipeModels.read(context, null, PalmDetector.DEFAULT_MODEL_ASSET));
            mRecognizer = GestureRecognizer.createFromOptions(context,
                    GestureRecognizer.GestureRecognizerOptions.builder()
                            .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(model).build())
                            .setRunningMode(RunningMode.IMAGE)
                            .setNumHands(maxHands)
                            .build());
        }

        /**
         * The hands in an upright picture: each its 21 landmarks, x then y, as fractions of the
         * picture, in MediaPipe's order, then which hand it is: 0 for the person's left, 1 for
         * their right, or -1 where MediaPipe doesn't say.
         */
        @WorkerThread
        @NonNull
        public List<float[]> detect(@NonNull Bitmap upright) {
            // Left open: closing it recycles the bitmap, which stays the caller's.
            GestureRecognizerResult result =
                    mRecognizer.recognize(new BitmapImageBuilder(upright).build());
            List<List<NormalizedLandmark>> hands = result.landmarks();
            List<List<Category>> sides = result.handedness();
            List<float[]> found = new ArrayList<>(hands.size());
            for (int hand = 0; hand < hands.size(); hand++) {
                List<NormalizedLandmark> landmarks = hands.get(hand);
                if (landmarks.size() < JOINTS) {
                    continue;
                }
                float[] values = new float[JOINTS * 2 + 1];
                for (int joint = 0; joint < JOINTS; joint++) {
                    values[joint * 2] = landmarks.get(joint).x();
                    values[joint * 2 + 1] = landmarks.get(joint).y();
                }
                values[JOINTS * 2] = side(hand < sides.size() ? sides.get(hand) : null);
                found.add(values);
            }
            return found;
        }

        /**
         * The person's hand MediaPipe names: 0 for their left, 1 for their right, -1 for none.
         * In a picture as the camera sees it, the hand it names is the person's own.
         */
        @VisibleForTesting
        static float side(@Nullable List<Category> categories) {
            if (categories == null || categories.isEmpty()) {
                return -1;
            }
            return LEFT.equals(categories.get(0).categoryName()) ? 0 : 1;
        }

        @Override
        public void close() {
            mRecognizer.close();
        }
    }

    /** ML Kit's selfie segmenter, made for live frames. Reads one picture at a time. */
    public static final class Matte implements Closeable {
        /** The segmenter. */
        @NonNull
        private final Segmenter mSegmenter;

        /** The last matte's columns. The reading thread only. */
        private int mWidth;

        /** The last matte's rows. The reading thread only. */
        private int mHeight;

        /** A segmenter. Check {@link #hasSegmenter()} first. */
        @AnyThread
        public Matte() {
            mSegmenter = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                    .enableRawSizeMask()
                    .build());
        }

        /**
         * How sure ML Kit is of a person at each point of an upright picture, from 0 to 1, row by
         * row over {@link #width()} columns and {@link #height()} rows that cover the picture;
         * none where ML Kit fails.
         */
        @WorkerThread
        @NonNull
        public float[] segment(@NonNull Bitmap upright) {
            SegmentationMask mask;
            try {
                mask = MlKitTasks.awaitFrameRead(mSegmenter.process(
                        InputImage.fromBitmap(upright, 0)), SLOW_READ_MILLIS, "Segmentation");
            } catch (ExecutionException | CancellationException e) {
                Log.w(TAG, "Segmentation failed", e);
                mWidth = 0;
                mHeight = 0;
                return new float[0];
            }
            mWidth = mask.getWidth();
            mHeight = mask.getHeight();
            ByteBuffer buffer = mask.getBuffer();
            buffer.rewind();
            FloatBuffer values = buffer.order(ByteOrder.nativeOrder()).asFloatBuffer();
            float[] matte = new float[mWidth * mHeight];
            values.get(matte);
            return matte;
        }

        /** The last matte's columns. */
        @WorkerThread
        public int width() {
            return mWidth;
        }

        /** The last matte's rows. */
        @WorkerThread
        public int height() {
            return mHeight;
        }

        @Override
        public void close() {
            mSegmenter.close();
        }
    }
}
