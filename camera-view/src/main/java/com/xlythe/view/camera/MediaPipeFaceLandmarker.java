package com.xlythe.view.camera;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult;
import com.xlythe.view.camera.gl.FaceMask;
import com.xlythe.view.camera.gl.TrackedFaces;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MediaPipe's face landmarker, behind {@link FaceTracker.Landmarker}. The only class that names
 * MediaPipe's face types, so an app without MediaPipe never loads it:
 * {@link FaceTracker#isAvailable} is asked first.
 */
@RequiresApi(24)
final class MediaPipeFaceLandmarker implements FaceTracker.Landmarker {
    /** Loaded to learn whether MediaPipe's vision tasks are on the classpath. */
    static final String MEDIAPIPE_CLASS =
            "com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker";

    /** The most faces found in one frame. Each costs a pass of the landmark model. */
    static final int MAX_FACES = 4;

    /**
     * Below this blendshape score a face isn't making the expression at all: a face at rest
     * scores a little on most of them.
     */
    static final float EXPRESSION_START = 0.2f;
    /** At this score and above a face makes the expression fully; few faces reach 1. */
    static final float EXPRESSION_FULL = 0.6f;

    /**
     * One call into the landmarker, in video or picture mode. MediaPipe's landmarker loads its
     * native library as its class loads, so a test stands in for it here instead.
     */
    @VisibleForTesting
    interface Detector {
        @NonNull
        FaceLandmarkerResult detect(@NonNull MPImage image, long timestampMillis);

        void close();
    }

    /** The landmarker, released by {@link #close}. */
    private final Detector mDetector;

    @VisibleForTesting
    MediaPipeFaceLandmarker(@NonNull Detector detector) {
        mDetector = detector;
    }

    /**
     * Builds the landmarker from a model.
     *
     * @param model the {@code .task} bundle, in a direct buffer as MediaPipe requires
     * @param video whether frames are a video, tracked from one to the next, or separate pictures
     * @throws RuntimeException if MediaPipe refuses the model
     */
    @NonNull
    static MediaPipeFaceLandmarker create(@NonNull Context context, @NonNull ByteBuffer model,
            boolean video) {
        FaceLandmarker landmarker = createLandmarker(context, model, video, video);
        return new MediaPipeFaceLandmarker(new Detector() {
            @NonNull
            @Override
            public FaceLandmarkerResult detect(@NonNull MPImage image, long timestampMillis) {
                return video ? landmarker.detectForVideo(image, timestampMillis)
                        : landmarker.detect(image);
            }

            @Override
            public void close() {
                landmarker.close();
            }
        });
    }

    @NonNull
    private static FaceLandmarker createLandmarker(@NonNull Context context,
            @NonNull ByteBuffer model, boolean video, boolean tryGpu) {
        if (tryGpu) {
            try {
                model.rewind();
                FaceLandmarker.FaceLandmarkerOptions gpuOptions =
                        FaceLandmarker.FaceLandmarkerOptions.builder()
                                .setBaseOptions(BaseOptions.builder()
                                        .setModelAssetBuffer(model)
                                        .setDelegate(Delegate.GPU)
                                        .build())
                                .setRunningMode(video ? RunningMode.VIDEO : RunningMode.IMAGE)
                                .setNumFaces(MAX_FACES)
                                .setOutputFaceBlendshapes(true)
                                .setOutputFacialTransformationMatrixes(true)
                                .build();
                return FaceLandmarker.createFromOptions(context, gpuOptions);
            } catch (RuntimeException | LinkageError gpuError) {
                Log.i("MediaPipeFaceLandmarker",
                        "GPU delegate unavailable for face landmarker; falling back to CPU",
                        gpuError);
            }
        }
        model.rewind();
        FaceLandmarker.FaceLandmarkerOptions cpuOptions =
                FaceLandmarker.FaceLandmarkerOptions.builder()
                        .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(model).build())
                        .setRunningMode(video ? RunningMode.VIDEO : RunningMode.IMAGE)
                        .setNumFaces(MAX_FACES)
                        .setOutputFaceBlendshapes(true)
                        .setOutputFacialTransformationMatrixes(true)
                        .build();
        return FaceLandmarker.createFromOptions(context, cpuOptions);
    }

    @WorkerThread
    @NonNull
    @Override
    public FaceTracker.Found detect(@NonNull Bitmap upright, long timestampMillis) {
        // Left open: closing it recycles the bitmap, which stays the caller's.
        MPImage image = new BitmapImageBuilder(upright).build();
        FaceLandmarkerResult result = mDetector.detect(image, timestampMillis);
        return new FaceTracker.Found(toFaces(result), toExpressions(result),
                toTransforms(result));
    }

    @Override
    public void close() {
        mDetector.close();
    }

    /**
     * How far each face makes each of {@link FaceMask}'s expressions, from its blendshapes, or
     * null where the result has none.
     */
    @VisibleForTesting
    @Nullable
    static List<float[]> toExpressions(@NonNull FaceLandmarkerResult result) {
        if (!result.faceBlendshapes().isPresent()) {
            return null;
        }
        List<List<Category>> found = result.faceBlendshapes().get();
        List<float[]> expressions = new ArrayList<>(found.size());
        for (List<Category> blendshapes : found) {
            Map<String, Float> scores = new HashMap<>();
            for (Category category : blendshapes) {
                scores.put(category.categoryName(), category.score());
            }
            expressions.add(expressions(scores));
        }
        return expressions;
    }

    /**
     * Each face's head pose, as MediaPipe's face geometry gives it: a 4x4 column-major matrix
     * from the canonical face's space to the camera's, or null where the result has none.
     */
    @VisibleForTesting
    @Nullable
    static List<float[]> toTransforms(@NonNull FaceLandmarkerResult result) {
        if (!result.facialTransformationMatrixes().isPresent()) {
            return null;
        }
        List<float[]> transforms = new ArrayList<>();
        for (float[] matrix : result.facialTransformationMatrixes().get()) {
            transforms.add(matrix.length == TrackedFaces.MATRIX_SIZE ? matrix.clone() : null);
        }
        return transforms;
    }

    /**
     * A face's expressions from its blendshape scores, by name: a blink is the less closed eye,
     * so a wink isn't one; a smile and raised brows are both sides together; an open mouth is
     * the jaw.
     */
    @VisibleForTesting
    @NonNull
    static float[] expressions(@NonNull Map<String, Float> scores) {
        float[] expressions = new float[FaceMask.EXPRESSION_COUNT];
        expressions[FaceMask.EXPRESSION_BLINK] = strength(Math.min(
                score(scores, "eyeBlinkLeft"), score(scores, "eyeBlinkRight")));
        expressions[FaceMask.EXPRESSION_SMILE] = strength((score(scores, "mouthSmileLeft")
                + score(scores, "mouthSmileRight")) / 2);
        expressions[FaceMask.EXPRESSION_MOUTH_OPEN] = strength(score(scores, "jawOpen"));
        expressions[FaceMask.EXPRESSION_BROWS_RAISED] = strength((score(scores, "browInnerUp")
                + score(scores, "browOuterUpLeft") + score(scores, "browOuterUpRight")) / 3);
        return expressions;
    }

    private static float score(@NonNull Map<String, Float> scores, @NonNull String name) {
        Float score = scores.get(name);
        return score == null ? 0f : score;
    }

    /** A score eased from none at {@link #EXPRESSION_START} to full at {@link #EXPRESSION_FULL}. */
    private static float strength(float score) {
        float t = Math.max(0f, Math.min(1f,
                (score - EXPRESSION_START) / (EXPRESSION_FULL - EXPRESSION_START)));
        return t * t * (3 - 2 * t);
    }

    /** Each face's landmarks as x, y and z in turn. */
    @VisibleForTesting
    @NonNull
    static List<float[]> toFaces(@NonNull FaceLandmarkerResult result) {
        List<List<NormalizedLandmark>> found = result.faceLandmarks();
        List<float[]> faces = new ArrayList<>(found.size());
        for (List<NormalizedLandmark> landmarks : found) {
            float[] face = new float[landmarks.size() * TrackedFaces.FLOATS_PER_LANDMARK];
            for (int i = 0; i < landmarks.size(); i++) {
                NormalizedLandmark landmark = landmarks.get(i);
                face[i * TrackedFaces.FLOATS_PER_LANDMARK] = landmark.x();
                face[i * TrackedFaces.FLOATS_PER_LANDMARK + 1] = landmark.y();
                face[i * TrackedFaces.FLOATS_PER_LANDMARK + 2] = landmark.z();
            }
            faces.add(face);
        }
        return faces;
    }
}
