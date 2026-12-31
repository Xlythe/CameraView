package com.xlythe.view.camera;

import android.util.Log;
import android.util.Size;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;
import com.xlythe.view.camera.gl.SegmentationMask;

import java.io.Closeable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;

/**
 * Turns the camera's frames into masks, for any backend that can deliver frames.
 *
 * <p>The counterpart of the CameraX analyzer, written against {@link FrameStream} rather than
 * against CameraX's own analysis - which is what makes it work on the Camera2 backend. The
 * model is the same and so is the arrangement; what differs is only where the frame comes
 * from, and a frame stream hands over the camera's own {@code Image}, which is exactly what the
 * model takes.</p>
 *
 * <p>Stream mode rather than single-image, which is what it is for: the segmenter keeps its
 * previous result and refines it, which is both faster and steadier across frames than
 * segmenting each one from nothing. A mask that flickers at the edges between frames is the
 * usual sign of the wrong mode.</p>
 *
 * <p>Frames are dropped rather than queued. A frame stream keeps only the newest frame, and each
 * frame is held until the model has finished with it, so a model slower than the frame rate
 * simply sees fewer frames - which is the behaviour wanted, because a backlog of masks describing
 * moments that have passed is worse than a mask that is merely recent.</p>
 *
 * @hide
 */
@RequiresApi(21)
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class SegmentationAnalyzer implements FrameStream.Analyzer, Closeable {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** How long a frame may take before it is logged as slow. It is waited for regardless. */
    private static final long SLOW_FRAME_MILLIS = 10_000;

    /** A class only ML Kit's selfie segmentation has, looked up to see whether the app has it. */
    private static final String ML_KIT_CLASS = "com.google.mlkit.vision.segmentation.Segmentation";

    /**
     * What every backend logs when ML Kit cannot build the segmenter. The model ships inside the
     * app, so this is ML Kit's setup failing, as when it was never initialised or a minifier
     * dropped its components, and the words stay clear of blaming the device.
     */
    public static final String UNAVAILABLE =
            "ML Kit's selfie segmenter is unavailable: ML Kit could not build its client";

    /**
     * The longest side of a frame the segmenter is given, on every backend.
     *
     * <p>The selfie model reads a frame of about 256 pixels a side, so a larger frame buys no
     * better mask. It costs a great deal, though: the mask comes back the size of the frame, a
     * float per pixel, and a phone's full analysis frame made each one 30 MB. The heap ran out,
     * segmenting stalled for seconds, and so did every picture drawn with the replacement.</p>
     */
    public static final int MAX_FRAME_SIDE = 384;

    /** The bound {@link #MAX_FRAME_SIDE} puts on a frame, as a backend's stream takes it. */
    @NonNull
    public static Size maxFrameSize() {
        return new Size(MAX_FRAME_SIDE, MAX_FRAME_SIDE);
    }

    /** The ML Kit selfie segmenter, released by {@link #close}. */
    private final Segmenter mSegmenter;
    /** Hears each mask, on {@link #mCallbackExecutor}. */
    private final CameraView.SegmentationListener mListener;
    /** Where {@link #mListener} is called. */
    private final Executor mCallbackExecutor;
    /**
     * Lets frames reach the model until {@link #close}, after which no mask is reported, and
     * releases the model once the frame it is reading is done.
     */
    private final ReleaseGate mGate = new ReleaseGate();

    public SegmentationAnalyzer(@NonNull CameraView.SegmentationListener listener,
            @NonNull Executor callbackExecutor) {
        this(listener, callbackExecutor,
                Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                        .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                        .enableRawSizeMask()
                        .build()));
    }

    /**
     * Whether ML Kit's selfie segmentation can be loaded.
     *
     * <p>Checked by name and without initializing the class, so a missing dependency is a false
     * here rather than a NoClassDefFoundError out of the constructor.</p>
     */
    @AnyThread
    static boolean isAvailable() {
        try {
            Class.forName(ML_KIT_CLASS, false, SegmentationAnalyzer.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError error) {
            return false;
        }
    }

    /** Runs frames through the given segmenter, which a test supplies in ML Kit's place. */
    @VisibleForTesting
    SegmentationAnalyzer(@NonNull CameraView.SegmentationListener listener,
            @NonNull Executor callbackExecutor, @NonNull Segmenter segmenter) {
        mListener = listener;
        mCallbackExecutor = callbackExecutor;
        mSegmenter = segmenter;
    }

    /**
     * Segments one frame, returning once the model has finished reading it.
     *
     * <p>The frame is valid only inside this call: the stream closes it, and on stopping closes
     * its reader, as soon as this returns. The model reads it on a thread of its own, so this
     * waits for the result, which is a mask rather than a reference to the frame.</p>
     *
     * <p>The mask is mirrored when the frame is, as a front camera's is, since the model sees the
     * frame unmirrored and the preview shows it mirrored. That is asked of each frame, not fixed
     * when segmenting starts, so a mask stays the right way round across a lens switch.</p>
     */
    @WorkerThread
    @Override
    public void onFrame(@NonNull FrameStream.Frame frame) {
        if (!mGate.enter()) {
            return;
        }
        try {
            segment(frame);
        } finally {
            mGate.exit();
        }
    }

    /** {@link #onFrame}, once the gate has let the frame through. */
    @WorkerThread
    private void segment(@NonNull FrameStream.Frame frame) {
        // Read now, since the frame is closed once the model has read it.
        long timestampNanos = frame.getTimestamp();
        InputImage input = MlKitFrames.inputImage(frame);
        boolean swapped = frame.getRotationDegrees() % 180 != 0;
        int sourceWidth = swapped ? input.getHeight() : input.getWidth();
        int sourceHeight = swapped ? input.getWidth() : input.getHeight();
        Task<com.google.mlkit.vision.segmentation.SegmentationMask> segmented;
        try {
            segmented = mSegmenter.process(input);
        } catch (RuntimeException error) {
            Log.w(TAG, "Segmentation could not start on this frame", error);
            return;
        }
        com.google.mlkit.vision.segmentation.SegmentationMask mask;
        try {
            mask = MlKitTasks.awaitFrameRead(segmented, SLOW_FRAME_MILLIS, "Segmenting a frame");
        } catch (ExecutionException | CancellationException error) {
            Log.w(TAG, "Segmentation failed", error);
            return;
        }
        SegmentationMask result = new SegmentationMask(mask.getBuffer(), mask.getWidth(),
                mask.getHeight(), sourceWidth, sourceHeight, frame.isMirrored(), timestampNanos);
        mCallbackExecutor.execute(() -> {
            if (!mGate.isClosed()) {
                mListener.onSegmentation(result);
            }
        });
    }

    /**
     * Releases the model, returning at once: ML Kit's teardown, and the frame the model may be
     * reading, are waited for on {@link ModelReleases}' thread. No mask is reported afterwards.
     */
    @AnyThread
    @Override
    public void close() {
        mGate.closeThenRelease(mSegmenter::close);
    }
}
