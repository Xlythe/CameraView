package com.xlythe.view.camera;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.Image;
import android.os.Build;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.gl.FaceMask;
import com.xlythe.view.camera.gl.FaceTopology;
import com.xlythe.view.camera.gl.TrackedFaces;

import java.io.Closeable;
import java.io.IOException;
import java.util.Collections;
import java.util.List;

/**
 * Finds the faces in camera frames, or in a picture, for a {@link FaceMask}: each face's 478
 * landmarks in 3D, joined into a mesh by the topology the model itself carries.
 *
 * <p>Frames arrive on a backend's analysis thread, are turned into a small upright bitmap there,
 * and are released before the model runs, so a slow model only means fewer frames are looked at.
 * In video mode the model follows each face from frame to frame rather than searching every
 * frame afresh, which is both faster and steadier.</p>
 *
 * @hide
 */
@RequiresApi(21)
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class FaceTracker implements FrameStream.Analyzer, Closeable {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /**
     * The longest side of a frame the model is given. Its face detector reads 128 pixels a side
     * and its landmark model 256 around each face, so a larger frame finds no more and costs
     * more to convert.
     */
    public static final int MAX_FRAME_SIDE = 640;

    /** Runs a model over an upright picture. MediaPipe's, outside tests. */
    interface Landmarker extends Closeable {
        /**
         * The faces in a picture.
         *
         * @param timestampMillis when the frame was taken, increasing from frame to frame in
         *     video mode, and ignored otherwise
         */
        @WorkerThread
        @NonNull
        Found detect(@NonNull Bitmap upright, long timestampMillis);

        @Override
        void close();
    }

    /** What a landmarker found in one picture. */
    static final class Found {
        /** Each face's landmarks, as x, y and z in turn: x and y fractions of the picture. */
        @NonNull final List<float[]> landmarks;
        /**
         * How far each face makes each of {@link FaceMask}'s expressions, in the order of
         * {@link #landmarks}, or null where the landmarker doesn't say.
         */
        @Nullable final List<float[]> expressions;
        /**
         * Each face's head pose, a 4x4 column-major matrix, in the order of {@link #landmarks},
         * or null where the landmarker doesn't say.
         */
        @Nullable final List<float[]> transforms;

        Found(@NonNull List<float[]> landmarks, @Nullable List<float[]> expressions) {
            this(landmarks, expressions, null);
        }

        Found(@NonNull List<float[]> landmarks, @Nullable List<float[]> expressions,
                @Nullable List<float[]> transforms) {
            this.landmarks = landmarks;
            this.expressions = expressions;
            this.transforms = transforms;
        }
    }

    /** Hears the faces in each frame, including frames with none. */
    public interface Listener {
        void onFaces(@NonNull TrackedFaces faces);
    }

    /** The model. */
    private final Landmarker mLandmarker;
    /** How the model's landmarks join up. */
    private final FaceTopology mTopology;
    /** Hears each frame's faces, on the thread the frame arrived on. */
    @Nullable private final Listener mListener;
    /**
     * Lets frames reach the model until {@link #close}, after which nothing is reported, and
     * releases the model once the frame it is reading is done.
     */
    private final ReleaseGate mGate = new ReleaseGate();
    /**
     * The timestamp last given to the model, which a video's must exceed. Analysis thread only.
     */
    private long mLastTimestampMillis = Long.MIN_VALUE;

    @VisibleForTesting
    FaceTracker(@NonNull Landmarker landmarker, @NonNull FaceTopology topology,
            @Nullable Listener listener) {
        mLandmarker = landmarker;
        mTopology = topology;
        mListener = listener;
    }

    /**
     * Whether faces can be found on this device: it runs a recent enough Android, and the app
     * includes MediaPipe's vision tasks.
     */
    public static boolean isAvailable() {
        return MediaPipeModels.isAvailable(MediaPipeFaceLandmarker.MEDIAPIPE_CLASS);
    }

    /**
     * Loads the mask's model and builds a tracker from it.
     *
     * @param video whether it is given camera frames, followed from one to the next, rather than
     *     separate pictures
     * @param listener hears each frame's faces; null for a tracker that is only asked about
     *     pictures
     * @return the tracker, or null, logged, when MediaPipe or the model is missing or refused
     */
    @Nullable
    public static FaceTracker create(@NonNull Context context, @NonNull FaceMask mask,
            boolean video, @Nullable Listener listener) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isAvailable()) {
            Log.w(TAG, "Face masks need API " + MediaPipeModels.MIN_SDK
                    + " and MediaPipe's tasks-vision");
            return null;
        }
        byte[] model;
        FaceTopology topology;
        try {
            String asset = mask.getModelAsset();
            model = MediaPipeModels.read(context, mask.getModelFile(),
                    asset == null ? FaceMask.DEFAULT_MODEL_ASSET : asset);
            topology = FaceTopology.read(model);
        } catch (IOException error) {
            Log.w(TAG, "Unable to read the face landmarker model", error);
            return null;
        }
        try {
            return new FaceTracker(MediaPipeFaceLandmarker.create(context,
                    MediaPipeModels.direct(model), video), topology, listener);
        } catch (RuntimeException | LinkageError error) {
            // MediaPipe's native library, or the model, failed to load. Reported rather than
            // thrown: a camera library may not take an app down because a vision dependency is
            // missing.
            Log.w(TAG, "MediaPipe would not build the face landmarker", error);
            return null;
        }
    }

    /** Finds the faces in a camera frame from a library stream, as {@link #track} does. */
    @WorkerThread
    @Override
    public void onFrame(@NonNull FrameStream.Frame frame) {
        if (!mGate.enter()) {
            return;
        }
        try {
            Bitmap upright;
            try {
                upright = UprightFrames.toBitmap(frame, MAX_FRAME_SIDE);
            } catch (RuntimeException error) {
                Log.w(TAG, "Unable to read a frame for faces", error);
                return;
            }
            trackUpright(upright, frame.getTimestamp(), frame.isMirrored());
        } finally {
            mGate.exit();
        }
    }

    /**
     * Finds the faces in a camera frame and reports them. The frame is read before the model
     * runs, so it may be released as soon as this returns.
     *
     * @param mirrored whether the preview shows this lens mirrored
     */
    @WorkerThread
    public void track(@NonNull Image image, int rotationDegrees, boolean mirrored) {
        if (!mGate.enter()) {
            return;
        }
        try {
            trackWhileOpen(image, rotationDegrees, mirrored);
        } finally {
            mGate.exit();
        }
    }

    /** {@link #track}, once the gate has let the frame through. */
    @WorkerThread
    private void trackWhileOpen(@NonNull Image image, int rotationDegrees, boolean mirrored) {
        long timestampNanos = image.getTimestamp();
        Bitmap upright;
        try {
            upright = UprightFrames.toBitmap(image, rotationDegrees, MAX_FRAME_SIDE);
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to read a frame for faces", error);
            return;
        }
        trackUpright(upright, timestampNanos, mirrored);
    }

    /** Finds the faces in a frame turned upright, and reports them. */
    @WorkerThread
    private void trackUpright(@NonNull Bitmap upright, long timestampNanos, boolean mirrored) {
        // A video's frames must be timed in order, and a lens switch or a clock that stalls
        // could otherwise hand the model the same millisecond twice.
        long timestampMillis = Math.max(timestampNanos / 1_000_000L, mLastTimestampMillis + 1);
        mLastTimestampMillis = timestampMillis;
        Found found = detect(upright, timestampMillis);
        int width = upright.getWidth();
        int height = upright.getHeight();
        upright.recycle();
        if (found == null || mGate.isClosed()) {
            return;
        }
        Listener listener = mListener;
        if (listener != null) {
            listener.onFaces(new TrackedFaces(mTopology, found.landmarks, found.expressions,
                    found.transforms, width, height, mirrored, timestampNanos));
        }
    }

    /**
     * Finds the faces in an upright picture, for drawing a mask onto it. In this tracker's
     * frame of reference the picture is never mirrored.
     *
     * @return the faces, none when the model failed
     */
    @WorkerThread
    @NonNull
    public TrackedFaces findFaces(@NonNull Bitmap upright) {
        Found found = null;
        if (mGate.enter()) {
            try {
                found = detect(upright, 0);
            } finally {
                mGate.exit();
            }
        }
        return new TrackedFaces(mTopology,
                found == null ? Collections.<float[]>emptyList() : found.landmarks,
                found == null ? null : found.expressions,
                found == null ? null : found.transforms, upright.getWidth(),
                upright.getHeight(), false /* mirrored */, 0);
    }

    /**
     * Releases the model, returning at once: MediaPipe's teardown, and the frame the model may be
     * reading, are waited for on {@link ModelReleases}' thread. Frames that arrive afterwards are
     * ignored.
     */
    @AnyThread
    @Override
    public void close() {
        mGate.closeThenRelease(mLandmarker::close);
    }

    /** The model's answer, or null, logged, when it failed. */
    @Nullable
    private Found detect(@NonNull Bitmap upright, long timestampMillis) {
        try {
            return mLandmarker.detect(upright, timestampMillis);
        } catch (RuntimeException error) {
            Log.w(TAG, "Finding faces failed", error);
            return null;
        }
    }
}
