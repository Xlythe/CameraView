package com.xlythe.sample.camera;

import static com.xlythe.sample.camera.MainActivity.TAG;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.Size;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.core.content.ContextCompat;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.PalmDetector;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * A palm timer, as Samsung's camera has: while it is on, a raised palm starts the self-timer. It
 * is off until it is turned on, and offered only where {@link PalmDetector} can run.
 *
 * <p>The gesture model is about 8 MB, so it is downloaded the first time the timer is turned on,
 * as an app would, rather than shipped inside the sample, and kept in the app's files after
 * that.</p>
 */
@MainThread
final class PalmTimer {
    /**
     * The lowest API this sample offers the timer on. The sample takes the newest MediaPipe,
     * whose tasks need API 28 from 1.3.0, and its manifest lets the rest of it run below that.
     */
    static final int MEDIAPIPE_MIN_SDK = Build.VERSION_CODES.P;

    /** Where Google publishes the gesture recognizer model PalmDetector runs. */
    static final String MODEL_URL = "https://storage.googleapis.com/mediapipe-models/"
            + "gesture_recognizer/gesture_recognizer/float16/1/gesture_recognizer.task";

    /** The frames the detector is given: plenty for a hand at arm's length, and cheap. */
    static final Size FRAME_SIZE = new Size(640, 480);

    /** How long the model's server may take to answer or send each piece, in ms. */
    private static final int TIMEOUT_MILLIS = 30_000;

    /** Hears the timer. */
    interface Listener {
        /** A palm was raised: the self-timer starts. */
        @MainThread
        void onPalm();

        /** The timer cannot run, its model unreachable or unreadable, and has turned off. */
        @MainThread
        void onUnavailable();
    }

    /** Fetches the model, if it is not here yet, and says where it is. */
    interface ModelSource {
        @WorkerThread
        @NonNull
        File fetch() throws IOException;
    }

    /** Builds the detector over a model. {@link PalmDetector} outside tests. */
    interface Detectors {
        /** @throws IllegalStateException if the detector cannot start, as PalmDetector's does */
        @NonNull
        FrameStream.Analyzer create(@NonNull File model, @NonNull PalmDetector.Listener listener);
    }

    /** The view whose frames are watched. */
    private final CameraView mCamera;
    /** Fetches the model, on {@link #mBackground}. */
    private final ModelSource mModel;
    /** Builds the detector once the model is here. */
    private final Detectors mDetectors;
    /** Where the model is fetched, off the main thread. */
    private final Executor mBackground;
    /** Hears the palms and failures. */
    private final Listener mListener;
    /** Brings a fetched model back to the main thread. */
    private final Handler mMain = new Handler(Looper.getMainLooper());

    /** Whether the timer is on. */
    private boolean mEnabled;
    /** Whether the model is being fetched, so turning the timer on twice fetches it once. */
    private boolean mFetching;
    /** Whether {@link #release} has been called, after which a fetched model is dropped. */
    private boolean mReleased;
    /** The detector, built once the model is here and while the timer is on; else null. */
    @Nullable
    private FrameStream.Analyzer mDetector;

    /** A timer over the camera, with the model downloaded into the app's files. */
    PalmTimer(@NonNull Context context, @NonNull CameraView camera, @NonNull Listener listener) {
        this(camera,
                () -> download(new File(context.getFilesDir(), PalmDetector.DEFAULT_MODEL_ASSET)),
                (model, palms) -> new PalmDetector(context, model, palms),
                Executors.newSingleThreadExecutor(), listener);
    }

    /** A timer with its model and detector from elsewhere, as a test gives them. */
    @VisibleForTesting
    PalmTimer(@NonNull CameraView camera, @NonNull ModelSource model,
            @NonNull Detectors detectors, @NonNull Executor background,
            @NonNull Listener listener) {
        mCamera = camera;
        mModel = model;
        mDetectors = detectors;
        mBackground = background;
        mListener = listener;
    }

    /** Whether this device can run the timer at all, so it is worth offering. */
    static boolean isOffered() {
        return Build.VERSION.SDK_INT >= MEDIAPIPE_MIN_SDK && PalmDetector.isAvailable();
    }

    /** Whether the timer is on. */
    boolean isEnabled() {
        return mEnabled;
    }

    /**
     * Turns the timer on or off. On, it fetches the model if it has to, then watches the
     * camera's frames once the camera is open; off, it stops watching and releases the model.
     */
    void setEnabled(boolean enabled) {
        if (mEnabled == enabled || mReleased) {
            return;
        }
        mEnabled = enabled;
        if (!enabled) {
            detach();
            return;
        }
        if (mFetching) {
            return;
        }
        mFetching = true;
        mBackground.execute(() -> {
            File model;
            try {
                model = mModel.fetch();
            } catch (IOException error) {
                Log.w(TAG, "The palm timer's model could not be fetched", error);
                mMain.post(() -> onModel(null));
                return;
            }
            mMain.post(() -> onModel(model));
        });
    }

    /** Watches again once the camera has opened: closing the camera ends any analysis. */
    void onCameraOpened() {
        attach();
    }

    /** Stops watching for good, releasing the model. */
    void release() {
        mReleased = true;
        mEnabled = false;
        detach();
    }

    /** Builds the detector over a fetched model, or turns the timer off without one. */
    private void onModel(@Nullable File model) {
        mFetching = false;
        if (!mEnabled || mReleased) {
            return;
        }
        if (model == null) {
            turnOff();
            return;
        }
        try {
            mDetector = mDetectors.create(model, mListener::onPalm);
        } catch (IllegalStateException error) {
            Log.w(TAG, "The palm timer could not start", error);
            turnOff();
            return;
        }
        attach();
    }

    /** Hands the camera's frames to the detector, if the timer is on and the camera open. */
    private void attach() {
        FrameStream.Analyzer detector = mDetector;
        if (!mEnabled || detector == null || !mCamera.isOpen() || mCamera.isAnalyzingFrames()) {
            return;
        }
        // The camera is open, so the permission was granted, but the user can revoke it while the
        // app is in the background.
        if (ContextCompat.checkSelfPermission(mCamera.getContext(), Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        FrameStream.Params params = new FrameStream.Params().setMaxSize(FRAME_SIZE);
        if (!mCamera.startFrameAnalysis(detector, params)) {
            Log.w(TAG, "This camera hands out no frames for the palm timer");
        }
    }

    /** Stops handing frames to the detector, and releases it. */
    private void detach() {
        FrameStream.Analyzer detector = mDetector;
        mDetector = null;
        if (detector == null) {
            return;
        }
        if (mCamera.isAnalyzingFrames()) {
            mCamera.stopFrameAnalysis();
        }
        if (detector instanceof Closeable) {
            try {
                ((Closeable) detector).close();
            } catch (IOException error) {
                Log.w(TAG, "The palm timer's model could not be released", error);
            }
        }
    }

    /** Turns off a timer that cannot run, and says so. */
    private void turnOff() {
        mEnabled = false;
        mListener.onUnavailable();
    }

    /** The model, downloaded into a file the first time and read from it after. */
    @WorkerThread
    @NonNull
    private static File download(@NonNull File model) throws IOException {
        if (model.isFile()) {
            return model;
        }
        // Written beside it and renamed once whole, so a download cut short is not a model.
        File partial = new File(model.getPath() + ".part");
        HttpURLConnection connection = (HttpURLConnection) new URL(MODEL_URL).openConnection();
        connection.setConnectTimeout(TIMEOUT_MILLIS);
        connection.setReadTimeout(TIMEOUT_MILLIS);
        try (InputStream in = connection.getInputStream();
             OutputStream out = new FileOutputStream(partial)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        } finally {
            connection.disconnect();
        }
        if (!partial.renameTo(model)) {
            throw new IOException("The palm model could not be moved into place");
        }
        return model;
    }
}
