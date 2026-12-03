package com.xlythe.view.camera;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reports when someone holds up an open palm, for a palm timer: Samsung's, Huawei's and
 * Xiaomi's cameras start the self-timer then. It only reports; starting a countdown, or anything
 * else, is the app's to do.
 *
 * <p>A frame analyzer, started with {@link CameraView#startFrameAnalysis} like any other, so it
 * works on every backend that hands out frames. It runs MediaPipe's gesture recognizer, which the
 * app adds itself: {@code com.google.mediapipe:tasks-vision}, and Google's
 * {@code gesture_recognizer.task} model, in the app's assets under {@link #DEFAULT_MODEL_ASSET}
 * or in a file. {@link #isAvailable()} says whether MediaPipe is there.</p>
 *
 * <p>The palm has to be held up for a moment, about half a second, so a wave does not count.
 * After reporting it waits for the palm to come down before reporting again, so one raised hand
 * is one report.</p>
 */
@RequiresApi(21)
public final class PalmDetector implements FrameStream.Analyzer, Closeable {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** Where the model is looked for in the app's assets, unless a file is given. */
    public static final String DEFAULT_MODEL_ASSET = "gesture_recognizer.task";

    /** The longest side of a frame the recognizer is given; it reads hands at 224 a side. */
    private static final int MAX_FRAME_SIDE = 640;

    /** Hears the palms. */
    public interface Listener {
        /** Called on the main thread once an open palm has been held up for a moment. */
        @UiThread
        void onPalm();
    }

    /** Runs a gesture model over an upright picture. MediaPipe's, outside tests. */
    @VisibleForTesting
    interface Recognizer extends Closeable {
        /**
         * Whether an open palm is held up in the picture.
         *
         * @param timestampMillis when the frame was taken, rising from frame to frame
         */
        @WorkerThread
        boolean hasOpenPalm(@NonNull Bitmap upright, long timestampMillis);

        @Override
        void close();
    }

    /** The gesture model, released by {@link #close}. */
    private final Recognizer mRecognizer;
    /** Hears the palms, on {@link #mCallbackExecutor}. */
    private final Listener mListener;
    /** Where {@link #mListener} is called. */
    private final Executor mCallbackExecutor;
    /** Decides from each frame's palm when to report. Frame thread only. */
    private final PalmTrigger mTrigger = new PalmTrigger();
    /** Whether {@link #close} has been called, after which nothing is reported. */
    private final AtomicBoolean mClosed = new AtomicBoolean();
    /** The timestamp last given to the model, which the next must exceed. Frame thread only. */
    private long mLastTimestampMillis = Long.MIN_VALUE;

    /**
     * Reads the model from the app's assets, under {@link #DEFAULT_MODEL_ASSET}.
     *
     * @throws IllegalStateException if MediaPipe or the model is missing; see
     *     {@link #isAvailable()}
     */
    public PalmDetector(@NonNull Context context, @NonNull Listener listener) {
        this(listener, new Handler(Looper.getMainLooper())::post,
                newRecognizer(context, null));
    }

    /**
     * Reads the model from a file the app downloaded.
     *
     * @throws IllegalStateException if MediaPipe or the model is missing; see
     *     {@link #isAvailable()}
     */
    public PalmDetector(@NonNull Context context, @NonNull File model,
            @NonNull Listener listener) {
        this(listener, new Handler(Looper.getMainLooper())::post,
                newRecognizer(context, model));
    }

    /** Runs frames through the given recognizer, which a test supplies in MediaPipe's place. */
    @VisibleForTesting
    PalmDetector(@NonNull Listener listener, @NonNull Executor callbackExecutor,
            @NonNull Recognizer recognizer) {
        mListener = listener;
        mCallbackExecutor = callbackExecutor;
        mRecognizer = recognizer;
    }

    /** Whether MediaPipe's gesture recognizer is in this app, on a device it runs on. */
    public static boolean isAvailable() {
        return MediaPipeModels.isAvailable(MediaPipeGestures.MEDIAPIPE_CLASS);
    }

    /** Loads the model into MediaPipe's recognizer. */
    @NonNull
    private static Recognizer newRecognizer(@NonNull Context context, @Nullable File model) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isAvailable()) {
            throw new IllegalStateException("The palm timer needs API " + MediaPipeModels.MIN_SDK
                    + " and MediaPipe: add com.google.mediapipe:tasks-vision to the app");
        }
        byte[] bytes;
        try {
            bytes = MediaPipeModels.read(context, model, DEFAULT_MODEL_ASSET);
        } catch (IOException error) {
            throw new IllegalStateException("The palm timer needs MediaPipe's gesture model: add "
                    + DEFAULT_MODEL_ASSET + " to the app's assets, or give its file", error);
        }
        try {
            return MediaPipeGestures.create(context, MediaPipeModels.direct(bytes));
        } catch (RuntimeException | LinkageError error) {
            throw new IllegalStateException("MediaPipe's gesture recognizer could not start",
                    error);
        }
    }

    /**
     * Looks for an open palm in one frame. The frame is read into a small upright picture first,
     * so it may be released as soon as this returns.
     */
    @WorkerThread
    @Override
    public void onFrame(@NonNull FrameStream.Frame frame) {
        if (mClosed.get()) {
            return;
        }
        long timestampNanos = frame.getImage().getTimestamp();
        Bitmap upright;
        try {
            upright = UprightFrames.toBitmap(frame.getImage(), frame.getRotationDegrees(),
                    MAX_FRAME_SIDE);
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to read a frame for palms", error);
            return;
        }
        long timestampMillis = Math.max(timestampNanos / 1_000_000L, mLastTimestampMillis + 1);
        mLastTimestampMillis = timestampMillis;
        boolean palm;
        try {
            palm = mRecognizer.hasOpenPalm(upright, timestampMillis);
        } catch (RuntimeException error) {
            Log.w(TAG, "Looking for a palm failed", error);
            return;
        } finally {
            upright.recycle();
        }
        // Timed by the frames themselves: a camera's clock may be either of two timebases, but
        // both count milliseconds alike, and a moment is a difference between two of them.
        if (mTrigger.onFrame(palm, timestampMillis) && !mClosed.get()) {
            mCallbackExecutor.execute(() -> {
                if (!mClosed.get()) {
                    mListener.onPalm();
                }
            });
        }
    }

    /** Releases the model. Stop the frame analysis it was started with as well. */
    @Override
    public void close() {
        if (mClosed.compareAndSet(false, true)) {
            mRecognizer.close();
        }
    }
}
