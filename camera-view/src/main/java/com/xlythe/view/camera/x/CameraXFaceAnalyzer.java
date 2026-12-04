package com.xlythe.view.camera.x;

import android.media.Image;
import android.util.Size;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.camera.core.ExperimentalGetImage;
import androidx.camera.core.ImageProxy;

import com.xlythe.view.camera.CameraXFrameAnalyzer;
import com.xlythe.view.camera.FaceTracker;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hands CameraX's analysis frames to a face tracker. The tracker reads each frame before it
 * returns, so the frame is closed straight after, and a slow model only means fewer frames.
 */
final class CameraXFaceAnalyzer implements CameraXFrameAnalyzer {
    /** Where the frames go. CameraView's to close, not this analyzer's. */
    private final FaceTracker mTracker;
    /** Whether {@link #close} has been called, after which frames are dropped. */
    private final AtomicBoolean mClosed = new AtomicBoolean();
    /**
     * Whether the frames come from a lens shown mirrored, as a front camera is. Set on the main
     * thread before each bind and read on the analysis thread.
     */
    private volatile boolean mMirrored;

    CameraXFaceAnalyzer(@NonNull FaceTracker tracker) {
        mTracker = tracker;
    }

    @MainThread
    @Override
    public void setMirrored(boolean mirrored) {
        mMirrored = mirrored;
    }

    /** Frames no larger than the tracker reads, as the Camera2 backend caps its stream. */
    @MainThread
    @NonNull
    @Override
    public Size getMaxSize() {
        return new Size(FaceTracker.MAX_FRAME_SIDE, FaceTracker.MAX_FRAME_SIDE);
    }

    @ExperimentalGetImage
    @Override
    public void analyze(@NonNull ImageProxy imageProxy) {
        try {
            Image image = imageProxy.getImage();
            if (!mClosed.get() && image != null) {
                mTracker.track(image, imageProxy.getImageInfo().getRotationDegrees(), mMirrored);
            }
        } finally {
            imageProxy.close();
        }
    }

    /** Stops taking frames. The tracker is left open for CameraView to close. */
    @Override
    public void close() {
        mClosed.set(true);
    }
}
