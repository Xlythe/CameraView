package com.xlythe.view.camera;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetector;
import com.google.mlkit.vision.face.FaceDetectorOptions;

import java.io.Closeable;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reports when everyone in frame smiles, for a smile shutter: Sony's and Samsung's take the
 * picture then. It only reports; taking the picture, or anything else, is the app's to do.
 *
 * <p>A frame analyzer, started with {@link CameraView#startFrameAnalysis} like any other, so it
 * works on every backend that hands out frames. It runs ML Kit's face detection, which the app
 * adds itself: {@code com.google.mlkit:face-detection}, which carries its model, or
 * {@code com.google.android.gms:play-services-mlkit-face-detection}, which downloads it through
 * Play services. {@link #isAvailable()} says whether either is there. Frames of about 640 by 480
 * are plenty for faces at arm's length, and {@link FrameStream.Params#setMaxSize} asks for
 * them.</p>
 *
 * <p>Everyone has to smile for a moment, about a third of a second, so a passing grin does not
 * count, and faces too small to matter, under a sixth of the frame across, are left out. After
 * reporting a smile it waits for the smiles to fade, or the faces to leave, before reporting
 * again, so one long smile is one report.</p>
 */
@RequiresApi(21)
public final class SmileDetector implements FrameStream.Analyzer, Closeable {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** Loaded to learn whether ML Kit's face detection is on the classpath. */
    private static final String ML_KIT_CLASS = "com.google.mlkit.vision.face.FaceDetection";

    /** How long a frame may take before it is logged as slow. It is waited for regardless. */
    private static final long SLOW_FRAME_MILLIS = 10_000;

    /**
     * The smallest face counted, as a fraction of the frame's width. A face further back is
     * someone walking past, whose smile the picture is not waiting for.
     */
    private static final float MIN_FACE_SIZE = 0.15f;

    /** Hears the smiles. */
    public interface Listener {
        /** Called on the main thread once everyone in frame has smiled for a moment. */
        @UiThread
        void onSmile();
    }

    /** ML Kit's face detector, released by {@link #close}. */
    private final FaceDetector mDetector;
    /** Hears the smiles, on {@link #mCallbackExecutor}. */
    private final Listener mListener;
    /** Where {@link #mListener} is called. */
    private final Executor mCallbackExecutor;
    /** Decides from each frame's smiles when to report. Read and written on the frame thread. */
    private final SmileTrigger mTrigger = new SmileTrigger();
    /** Whether {@link #close} has been called, after which nothing is reported. */
    private final AtomicBoolean mClosed = new AtomicBoolean();

    /**
     * @throws IllegalStateException if ML Kit's face detection is missing; see
     *     {@link #isAvailable()}
     */
    public SmileDetector(@NonNull Listener listener) {
        this(listener, new Handler(Looper.getMainLooper())::post, newDetector());
    }

    /** Runs frames through the given detector, which a test supplies in ML Kit's place. */
    @VisibleForTesting
    SmileDetector(@NonNull Listener listener, @NonNull Executor callbackExecutor,
            @NonNull FaceDetector detector) {
        mListener = listener;
        mCallbackExecutor = callbackExecutor;
        mDetector = detector;
    }

    /**
     * Whether ML Kit's face detection is in this app.
     *
     * <p>Checked by name and without initializing the class, so a missing dependency is a false
     * here rather than a NoClassDefFoundError out of the constructor.</p>
     */
    public static boolean isAvailable() {
        try {
            Class.forName(ML_KIT_CLASS, false, SmileDetector.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError error) {
            return false;
        }
    }

    /** Builds ML Kit's detector, asking for the smile classification and only that. */
    @NonNull
    private static FaceDetector newDetector() {
        if (!isAvailable()) {
            throw new IllegalStateException("Smile detection needs ML Kit's face detection: add"
                    + " com.google.mlkit:face-detection to the app");
        }
        try {
            return FaceDetection.getClient(new FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                    .setMinFaceSize(MIN_FACE_SIZE)
                    .build());
        } catch (RuntimeException | LinkageError error) {
            // Building the client is what reaches for the model, and it throws rather than
            // returning anything when ML Kit was never initialised.
            throw new IllegalStateException("ML Kit's face detection could not start", error);
        }
    }

    /**
     * Looks for smiles in one frame, returning once the model has finished reading it, since the
     * stream closes the frame as soon as this returns.
     */
    @WorkerThread
    @Override
    public void onFrame(@NonNull FrameStream.Frame frame) {
        if (mClosed.get()) {
            return;
        }
        // Read now, since the frame is closed once the model has read it.
        long timestampNanos = frame.getImage().getTimestamp();
        Task<List<com.google.mlkit.vision.face.Face>> detected;
        try {
            detected = mDetector.process(InputImage.fromMediaImage(
                    frame.getImage(), frame.getRotationDegrees()));
        } catch (RuntimeException error) {
            Log.w(TAG, "Face detection could not start on this frame", error);
            return;
        }
        List<com.google.mlkit.vision.face.Face> faces;
        try {
            faces = MlKitTasks.awaitFrameRead(detected, SLOW_FRAME_MILLIS, "Finding smiles");
        } catch (ExecutionException | CancellationException error) {
            Log.w(TAG, "Face detection failed", error);
            return;
        }
        float[] smiles = new float[faces.size()];
        for (int i = 0; i < smiles.length; i++) {
            Float smiling = faces.get(i).getSmilingProbability();
            // A face it could not classify, turned away, say, is not known to smile.
            smiles[i] = smiling != null ? smiling : Float.NaN;
        }
        if (mTrigger.onFrame(smiles, timestampNanos)) {
            mCallbackExecutor.execute(() -> {
                if (!mClosed.get()) {
                    mListener.onSmile();
                }
            });
        }
    }

    /** Releases the model. Stop the frame analysis it was started with as well. */
    @Override
    public void close() {
        if (mClosed.compareAndSet(false, true)) {
            mDetector.close();
        }
    }

    /**
     * Decides, frame by frame, when everyone has smiled long enough to report, and when the
     * smiles have faded enough to report again.
     */
    @VisibleForTesting
    static final class SmileTrigger {
        /** How sure the model has to be that a face smiles for it to count. */
        static final float SMILING = 0.7f;
        /**
         * How far a smile has to fade before another is reported, below {@link #SMILING} so that
         * a smile wavering around it is still one smile.
         */
        static final float FADED = 0.3f;
        /** How long everyone has to smile, in nanoseconds, the frames' own clock. */
        static final long HOLD_NANOS = 300_000_000L;

        /** When everyone started smiling, or -1 while someone is not. */
        private long mSmilingSinceNanos = -1;
        /** Whether these smiles were reported, so they are not again until they fade. */
        private boolean mReported;

        /**
         * Takes one frame's faces.
         *
         * @param smiles each face's smiling probability, NaN where the model could not say
         * @return whether to report a smile now
         */
        boolean onFrame(@NonNull float[] smiles, long timestampNanos) {
            if (mReported) {
                if (smiles.length == 0 || anyBelow(smiles, FADED)) {
                    mReported = false;
                    mSmilingSinceNanos = -1;
                }
                return false;
            }
            if (smiles.length == 0 || anyBelow(smiles, SMILING)) {
                mSmilingSinceNanos = -1;
                return false;
            }
            if (mSmilingSinceNanos < 0) {
                mSmilingSinceNanos = timestampNanos;
            }
            if (timestampNanos - mSmilingSinceNanos >= HOLD_NANOS) {
                mReported = true;
                return true;
            }
            return false;
        }

        /** Whether any face is below a probability, or could not be classified. */
        private static boolean anyBelow(float[] smiles, float threshold) {
            for (float smile : smiles) {
                if (!(smile >= threshold)) {
                    return true;
                }
            }
            return false;
        }
    }
}
